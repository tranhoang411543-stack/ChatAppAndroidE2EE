import {
  IsInt,
  IsNotEmpty,
  IsString,
  IsUUID,
  MaxLength,
  Min,
} from "class-validator";
import {
  Body,
  Controller,
  Delete,
  Get,
  Headers,
  HttpCode,
  HttpStatus,
  Injectable,
  Param,
  ParseUUIDPipe,
  Post,
  Put,
  Req,
  Res,
  UseGuards,
} from "@nestjs/common";
import { Request, Response } from "express";
import { QueryResult, QueryResultRow } from "pg";
import { createHash, randomUUID, timingSafeEqual } from "node:crypto";
import { mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { dirname, isAbsolute, join, resolve, sep } from "node:path";
import { DatabaseService } from "./database";
import {
  AuthenticatedActor,
  badRequest,
  conflict,
  decodeExact,
  DomainError,
  encodeBase64Url,
  forbidden,
  notFound,
  requestActor,
  sha256,
  unauthorized,
} from "./common";
import { AuthGuard } from "./auth.service";
import { RealtimeService } from "./realtime";
import { lockActiveChatDevice, lockWritableChat, requireAttachmentNonceReservation, requireChatFields,
  requireChatNonce, requireGroupKeyCoverage } from "./chat-keys";

export class InitiateAttachmentDto {
  @IsUUID()
  attachmentId!: string;

  @IsUUID("4") keyId!: string;
  @IsUUID("4") clientMessageId!: string;
  @IsUUID("4") reservationId!: string;

  @IsInt()
  @Min(1)
  expectedSize!: number;

  @IsInt()
  @Min(1)
  expectedChunkCount!: number;

  @IsString()
  @IsNotEmpty()
  @MaxLength(128)
  ciphertextSha256!: string;


}

interface Row extends Record<string, unknown> {
  id?: string;
  conversation_id?: string;
  user_id?: string;
  member_status?: string;
  uploader_device_id?: string;
  attachment_status?: string;
  expected_size?: string | number;
  expected_chunk_count?: number;
  received_size?: string | number;
  [key: string]: unknown;
}

interface QueryExecutor {
  query<T extends QueryResultRow = QueryResultRow>(
    text: string,
    values?: unknown[],
  ): Promise<QueryResult<T>>;
}

interface StoredChunk {
  chunk_index: number;
  chunk_size: number;
  ciphertext_sha256: Buffer;
  relative_path: string;
}

interface AttachmentEvent {
  attachmentId: string;
  conversationId: string;
  recipientUserIds: string[];
}

@Injectable()
export class AttachmentService {
  private readonly root = resolve(process.env.CHATAPP_STORAGE_ROOT || "storage");
  private readonly maxChunkBytes = 1024 * 1024;

  constructor(
    private readonly db: DatabaseService,
    private readonly realtime: RealtimeService,
  ) {}

  async initiate(
    actor: AuthenticatedActor,
    conversationId: string,
    request: InitiateAttachmentDto,
  ): Promise<Record<string, unknown>> {
    const attachmentId = request.attachmentId.toLowerCase();
    const keyId = request.keyId.toLowerCase();
    const clientMessageId = request.clientMessageId.toLowerCase();
    const reservationId = request.reservationId.toLowerCase();
    return this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const chat = await lockWritableChat(client, actor, conversationId, keyId);
      await requireGroupKeyCoverage(client, chat);
      if (!Number.isSafeInteger(request.expectedSize) || request.expectedSize <= 28 * request.expectedChunkCount ||
          Math.ceil(request.expectedSize / this.maxChunkBytes) !== request.expectedChunkCount) {
        throw badRequest("ATTACHMENT_CHUNK_COUNT_INVALID", "The encrypted size and chunk count do not match.");
      }
      const totalHash = decodeExact(request.ciphertextSha256, 32, "ciphertextSha256");
      const existing = (await client.query<Row>("SELECT * FROM attachments WHERE id=$1", [attachmentId])).rows[0];
      if (existing) {
        if (existing.conversation_id === conversationId && existing.uploader_device_id === actor.deviceId &&
            existing.key_id === keyId && existing.client_message_id === clientMessageId &&
            existing.reservation_id === reservationId && Number(existing.expected_size) === request.expectedSize &&
            Number(existing.expected_chunk_count) === request.expectedChunkCount &&
            (existing.ciphertext_sha256 as Buffer).equals(totalHash)) return this.response(existing);
        throw conflict("ATTACHMENT_ID_ALREADY_USED", "This attachment ID is already in use.");
      }
      const { chunkLimit } = await requireAttachmentNonceReservation(
        client, actor, keyId, clientMessageId, attachmentId, reservationId,
      );
      if (request.expectedChunkCount > chunkLimit) {
        throw badRequest("ATTACHMENT_CHUNK_COUNT_INVALID", "The attachment exceeds its reserved chunk count.");
      }
      await client.query(
        "INSERT INTO attachments(id,conversation_id,uploader_device_id,key_id,client_message_id," +
        "reservation_id,expected_size,expected_chunk_count,ciphertext_sha256,attachment_status,received_size,created_at) " +
        "VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,'PENDING',0,now())",
        [attachmentId,conversationId,actor.deviceId,keyId,clientMessageId,
          reservationId,request.expectedSize,request.expectedChunkCount,totalHash],
      );
      return this.response({
        id: attachmentId,
        conversation_id: conversationId,
        attachment_status: "PENDING",
        expected_size: request.expectedSize,
        received_size: 0,
        expected_chunk_count: request.expectedChunkCount,
      });
    });
  }

  async uploadChunk(
    actor: AuthenticatedActor,
    attachmentId: string,
    chunkIndex: number,
    suppliedHash: string,
    ciphertext: Buffer,
  ): Promise<Record<string, unknown>> {
    const outcome = await this.db.tx(async (client) => {
      const attachment = await this.lockUploadingAttachment(client, actor, attachmentId);
      if (attachment.attachment_status !== "PENDING") {
        throw conflict("ATTACHMENT_NOT_UPLOADABLE", "This attachment is no longer accepting chunks.");
      }
      if (chunkIndex < 0 || chunkIndex >= Number(attachment.expected_chunk_count)) {
        throw badRequest("ATTACHMENT_CHUNK_INDEX_INVALID", "The chunk index is outside the attachment range.");
      }
      if (!Buffer.isBuffer(ciphertext) || ciphertext.length <= 28 || ciphertext.length > this.maxChunkBytes) {
        throw badRequest("ATTACHMENT_CHUNK_SIZE_INVALID", "The encrypted chunk has an invalid size.");
      }
      await requireChatNonce(client, actor, String(attachment.key_id), ciphertext.subarray(0, 12),
        String(attachment.client_message_id), attachmentId, chunkIndex + 1, String(attachment.reservation_id));
      const hash = decodeExact(suppliedHash || "", 32, "chunkSha256");
      if (!timingSafeEqual(hash, sha256(ciphertext))) {
        throw badRequest("ATTACHMENT_CHUNK_HASH_INVALID", "The encrypted chunk hash does not match its bytes.");
      }
      const existingResult = await client.query<StoredChunk>(
        "SELECT chunk_index, chunk_size, ciphertext_sha256, relative_path " +
        "FROM attachment_chunks WHERE attachment_id = $1 AND chunk_index = $2",
        [attachmentId, chunkIndex],
      );
      const existing = existingResult.rows[0];
      if (existing) {
        if (existing.chunk_size === ciphertext.length && timingSafeEqual(existing.ciphertext_sha256, hash)) {
          return { response: this.response(attachment), writtenPath: undefined };
        }
        throw conflict("ATTACHMENT_CHUNK_ALREADY_EXISTS", "This chunk index is already occupied.");
      }
      const received = Number(attachment.received_size);
      const expected = Number(attachment.expected_size);
      if (received + ciphertext.length > expected) {
        throw badRequest("ATTACHMENT_EXCEEDS_DECLARED_SIZE", "The encrypted attachment exceeds its declared size.");
      }
      const relativePath = "unified-attachments/" + attachmentId + "/" + chunkIndex + ".bin";
      await this.writeChunk(relativePath, ciphertext);
      try {
        await client.query(
          "INSERT INTO attachment_chunks (attachment_id, chunk_index, chunk_size, ciphertext_sha256, relative_path, created_at) " +
          "VALUES ($1, $2, $3, $4, $5, now())",
          [attachmentId, chunkIndex, ciphertext.length, hash, relativePath],
        );
        await client.query(
          "UPDATE attachments SET received_size = received_size + $1 WHERE id = $2",
          [ciphertext.length, attachmentId],
        );
      } catch (error) {
        await this.deleteChunk(relativePath);
        throw error;
      }
      return {
        response: this.response({
          ...attachment,
          received_size: received + ciphertext.length,
        }),
        writtenPath: undefined,
      };
    });
    return outcome.response;
  }

  async finalizeUpload(actor: AuthenticatedActor, attachmentId: string): Promise<Record<string, unknown>> {
    const result = await this.db.tx(async (client) => {
      const attachment = await this.lockUploadingAttachment(client, actor, attachmentId);
      if (attachment.attachment_status === "READY") {
        return { response: this.response(attachment), event: undefined, failure: undefined };
      }
      if (attachment.attachment_status !== "PENDING") {
        throw conflict("ATTACHMENT_NOT_FINALIZABLE", "This attachment cannot be finalized.");
      }
      const chunks = await client.query<StoredChunk>(
        "SELECT chunk_index, chunk_size, ciphertext_sha256, relative_path " +
        "FROM attachment_chunks WHERE attachment_id = $1 ORDER BY chunk_index ASC",
        [attachmentId],
      );
      const rows = chunks.rows;
      const expectedCount = Number(attachment.expected_chunk_count);
      const expectedSize = Number(attachment.expected_size);
      const receivedSize = Number(attachment.received_size);
      if (rows.length !== expectedCount || receivedSize !== expectedSize ||
          rows.some((chunk, index) => Number(chunk.chunk_index) !== index)) {
        throw conflict("ATTACHMENT_INCOMPLETE", "Upload every encrypted chunk before finalizing the attachment.");
      }
      const hash = createHash("sha256");
      for (const chunk of rows) hash.update(await this.readChunk(chunk.relative_path));
      const actualHash = hash.digest();
      if (!timingSafeEqual(Buffer.from(attachment.ciphertext_sha256 as Buffer), actualHash)) {
        await client.query(
          "UPDATE attachments SET attachment_status = 'ABORTED' WHERE id = $1",
          [attachmentId],
        );
        return { response: undefined, event: undefined, failure: "ATTACHMENT_HASH_INVALID" };
      }
      await client.query(
        "UPDATE attachments SET attachment_status = 'READY', finalized_at = now() WHERE id = $1",
        [attachmentId],
      );
      const recipients = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id = $1 " +
        "AND member_status = 'ACTIVE' AND user_id <> $2",
        [attachment.conversation_id, actor.userId],
      );
      return {
        response: this.response({ ...attachment, attachment_status: "READY", finalized_at: new Date() }),
        event: {
          attachmentId,
          conversationId: String(attachment.conversation_id),
          recipientUserIds: recipients.rows.map((row) => row.user_id),
        } as AttachmentEvent,
        failure: undefined,
      };
    });
    if (result.failure) {
      throw badRequest("ATTACHMENT_HASH_INVALID", "The encrypted attachment hash does not match its chunks.");
    }
    if (result.event) {
      this.realtime.publishAttachment(
        result.event.attachmentId,
        result.event.conversationId,
        result.event.recipientUserIds,
      );
    }
    return result.response!;
  }

  async abortUpload(actor: AuthenticatedActor, attachmentId: string): Promise<void> {
    const chunks = await this.db.tx(async client => {
      await lockActiveChatDevice(client, actor);
      const { rows: [attachment] } = await client.query<Row>(
        "SELECT conversation_id,uploader_device_id FROM attachments WHERE id=$1", [attachmentId],
      );
      if (!attachment) return [];
      if (attachment.uploader_device_id !== actor.deviceId) throw forbidden("ATTACHMENT_UPLOAD_ACCESS_DENIED");
      await lockWritableChat(client, actor, String(attachment.conversation_id));
      const aborted = await client.query(
        "UPDATE attachments SET attachment_status='ABORTED' WHERE id=$1 " +
        "AND NOT EXISTS (SELECT 1 FROM message_attachments WHERE attachment_id=$1)", [attachmentId],
      );
      if (!aborted.rowCount) return [];
      const { rows } = await client.query<{ relative_path: string }>(
        "DELETE FROM attachment_chunks WHERE attachment_id=$1 RETURNING relative_path", [attachmentId],
      );
      return rows;
    });
    for (const chunk of chunks) await this.deleteChunk(chunk.relative_path);
  }

  async manifest(actor: AuthenticatedActor, attachmentId: string): Promise<Record<string, unknown>> {
    const attachment = await this.loadAuthorizedAttachment(actor, attachmentId);
    return {
      id: attachment.id,
      conversationId: attachment.conversation_id,
      uploaderDeviceId: attachment.uploader_device_id,
      keyId: attachment.key_id,
      expectedSize: Number(attachment.expected_size),
      expectedChunkCount: Number(attachment.expected_chunk_count),
      ciphertextSha256: encodeBase64Url(Buffer.from(attachment.ciphertext_sha256 as Buffer)),
    };
  }

  async downloadChunk(actor: AuthenticatedActor, attachmentId: string, chunkIndex: number): Promise<Buffer> {
    await this.loadAuthorizedAttachment(actor, attachmentId);
    const chunk = await this.db.query<{ relative_path: string }>(
      "SELECT relative_path FROM attachment_chunks WHERE attachment_id = $1 AND chunk_index = $2",
      [attachmentId, chunkIndex],
    );
    if (!chunk.rowCount) throw notFound("ATTACHMENT_CHUNK_NOT_FOUND");
    return this.readChunk(chunk.rows[0].relative_path);
  }

  private async loadAuthorizedAttachment(actor: AuthenticatedActor, attachmentId: string): Promise<Row> {
    const result = await this.db.query<Row>(
      "SELECT a.* FROM attachments a WHERE a.id=$1 AND NOT EXISTS (" +
      "SELECT 1 FROM message_attachments ma JOIN encrypted_messages m ON m.id=ma.message_id " +
      "WHERE ma.attachment_id=a.id AND m.recalled_at IS NOT NULL)",
      [attachmentId],
    );
    const attachment = result.rows[0];
    if (!attachment) throw notFound("ATTACHMENT_NOT_FOUND");
    const member = await this.db.query<Row>(
      "SELECT 1 FROM conversation_members " +
      "WHERE conversation_id = $1 AND user_id = $2 AND member_status = 'ACTIVE'",
      [attachment.conversation_id, actor.userId],
    );
    if (!member.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
    if (attachment.attachment_status !== "READY") {
      throw conflict("ATTACHMENT_NOT_READY", "This attachment is not ready to download.");
    }
    return attachment;
  }

  private async lockUploadingAttachment(client: QueryExecutor, actor: AuthenticatedActor, attachmentId: string): Promise<Row> {
    await lockActiveChatDevice(client, actor);
    const { rows: [initial] } = await client.query<Row>("SELECT * FROM attachments WHERE id=$1", [attachmentId]);
    if (!initial) throw notFound("ATTACHMENT_NOT_FOUND");
    if (initial.uploader_device_id !== actor.deviceId) throw forbidden("ATTACHMENT_UPLOAD_ACCESS_DENIED");
    await lockWritableChat(client, actor, String(initial.conversation_id), String(initial.key_id));
    const { rows: [attachment] } = await client.query<Row>("SELECT * FROM attachments WHERE id=$1 FOR UPDATE", [attachmentId]);
    if (!attachment) throw notFound("ATTACHMENT_NOT_FOUND");
    return attachment;
  }

  private response(attachment: Row): Record<string, unknown> {
    return {
      id: attachment.id,
      conversationId: attachment.conversation_id,
      status: attachment.attachment_status,
      expectedSize: Number(attachment.expected_size),
      receivedSize: Number(attachment.received_size),
      expectedChunkCount: Number(attachment.expected_chunk_count),
    };
  }

  private resolveStoragePath(relativePath: string): string {
    if (isAbsolute(relativePath)) throw badRequest("INVALID_STORAGE_PATH", "The attachment path is invalid.");
    const path = resolve(this.root, relativePath);
    if (path !== this.root && !path.startsWith(this.root + sep)) {
      throw badRequest("INVALID_STORAGE_PATH", "The attachment path is invalid.");
    }
    return path;
  }

  private async writeChunk(relativePath: string, bytes: Buffer): Promise<void> {
    const target = this.resolveStoragePath(relativePath);
    const temporary = join(dirname(target), "upload-" + randomUUID() + ".tmp");
    try {
      await mkdir(dirname(target), { recursive: true });
      await writeFile(temporary, bytes, { flag: "wx" });
      await rename(temporary, target);
    } catch {
      await rm(temporary, { force: true }).catch(() => undefined);
      throw new DomainError(503, "CIPHERTEXT_STORAGE_UNAVAILABLE", "Encrypted attachment storage is unavailable.");
    }
  }

  private async readChunk(relativePath: string): Promise<Buffer> {
    try {
      return await readFile(this.resolveStoragePath(relativePath));
    } catch {
      throw notFound("ATTACHMENT_CHUNK_NOT_FOUND");
    }
  }

  private async deleteChunk(relativePath: string): Promise<void> {
    await rm(this.resolveStoragePath(relativePath), { force: true }).catch(() => undefined);
  }
}

@Controller("v1")
@UseGuards(AuthGuard)
export class AttachmentController {
  constructor(private readonly attachments: AttachmentService) {}

  @Post("conversations/:conversationId/attachments")
  @HttpCode(HttpStatus.OK)
  initiate(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: InitiateAttachmentDto,
  ): Promise<Record<string, unknown>> {
    requireChatFields(request.body, ["keyId", "clientMessageId", "reservationId", "attachmentId",
      "expectedSize", "expectedChunkCount", "ciphertextSha256"]);
    return this.attachments.initiate(requestActor(request), conversationId.toLowerCase(), body);
  }

  @Put("attachments/:attachmentId/chunks/:chunkIndex")
  @HttpCode(HttpStatus.OK)
  upload(
    @Req() request: Request,
    @Param("attachmentId", new ParseUUIDPipe({ version: "4" })) attachmentId: string,
    @Param("chunkIndex") rawIndex: string,
    @Headers("X-Chunk-Sha256") chunkHash: string | undefined,
  ): Promise<Record<string, unknown>> {
    if (!/^\d+$/.test(rawIndex) || !Number.isSafeInteger(Number(rawIndex))) {
      throw badRequest("ATTACHMENT_CHUNK_INDEX_INVALID", "The chunk index is outside the attachment range.");
    }
    if (request.header("Content-Type")?.split(";")[0].trim().toLowerCase() !== "application/octet-stream") {
      throw new DomainError(415, "UNSUPPORTED_MEDIA_TYPE", "The encrypted chunk must use application/octet-stream.");
    }
    if (!Buffer.isBuffer(request.body)) throw badRequest("MALFORMED_REQUEST", "The request body is malformed.");
    return this.attachments.uploadChunk(
      requestActor(request),
      attachmentId.toLowerCase(),
      Number(rawIndex),
      chunkHash || "",
      request.body,
    );
  }

  @Post("attachments/:attachmentId/finalize")
  @HttpCode(HttpStatus.OK)
  finalize(
    @Req() request: Request,
    @Param("attachmentId", new ParseUUIDPipe({ version: "4" })) attachmentId: string,
  ): Promise<Record<string, unknown>> {
    return this.attachments.finalizeUpload(requestActor(request), attachmentId.toLowerCase());
  }

  @Get("attachments/:attachmentId")
  manifest(
    @Req() request: Request,
    @Param("attachmentId", new ParseUUIDPipe({ version: "4" })) attachmentId: string,
  ): Promise<Record<string, unknown>> {
    return this.attachments.manifest(requestActor(request), attachmentId.toLowerCase());
  }

  @Delete("attachments/:attachmentId/upload")
  @HttpCode(HttpStatus.NO_CONTENT)
  abort(
    @Req() request: Request,
    @Param("attachmentId", new ParseUUIDPipe({ version: "4" })) attachmentId: string,
  ): Promise<void> {
    return this.attachments.abortUpload(requestActor(request), attachmentId.toLowerCase());
  }

  @Get("attachments/:attachmentId/chunks/:chunkIndex")
  async download(
    @Req() request: Request,
    @Param("attachmentId", new ParseUUIDPipe({ version: "4" })) attachmentId: string,
    @Param("chunkIndex") rawIndex: string,
    @Res() response: Response,
  ): Promise<void> {
    if (!/^\d+$/.test(rawIndex) || !Number.isSafeInteger(Number(rawIndex))) {
      throw badRequest("ATTACHMENT_CHUNK_INDEX_INVALID", "The chunk index is outside the attachment range.");
    }
    const bytes = await this.attachments.downloadChunk(
      requestActor(request),
      attachmentId.toLowerCase(),
      Number(rawIndex),
    );
    response.status(HttpStatus.OK).type("application/octet-stream").send(bytes);
  }
}
