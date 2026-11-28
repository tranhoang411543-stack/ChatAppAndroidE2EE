import {
  ArrayMaxSize,
  ArrayMinSize,
  IsArray,
  IsInt,
  IsIn,
  IsNotEmpty,
  IsOptional,
  IsString,
  IsUUID,
  Max,
  MaxLength,
  Min,
  ValidateNested,
} from "class-validator";
import { Type } from "class-transformer";
import {
  Body,
  Controller,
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
  decodeBase64Url,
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

export class AttachmentEnvelopeDto {
  @IsUUID()
  recipientDeviceId!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(1024)
  ephemeralPublicKey!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(256)
  hkdfSalt!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(128)
  nonce!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(256)
  encryptedFileKey!: string;
}

export class InitiateAttachmentDto {
  @IsUUID()
  attachmentId!: string;

  @IsInt()
  @Min(1)
  membershipVersion!: number;

  @IsOptional()
  @IsIn([1, 2, 3])
  protocolVersion?: number;

  @IsInt()
  @Min(1)
  expectedSize!: number;

  @IsInt()
  @Min(1)
  @Max(25)
  expectedChunkCount!: number;

  @IsString()
  @IsNotEmpty()
  @MaxLength(128)
  ciphertextSha256!: string;

  @IsOptional()
  @IsArray()
  @ArrayMaxSize(50)
  @ValidateNested({ each: true })
  @Type(() => AttachmentEnvelopeDto)
  recipientEnvelopes!: AttachmentEnvelopeDto[];
}

interface Row extends Record<string, unknown> {
  id?: string;
  conversation_id?: string;
  user_id?: string;
  member_status?: string;
  uploader_device_id?: string;
  attachment_status?: string;
  membership_version?: string | number;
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
  private readonly maxAttachmentBytes = 25 * 1024 * 1024;
  private readonly maxChunkBytes = 1024 * 1024;
  private readonly maxKeyEnvelopeBytes = 2048;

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
    return this.db.tx(async (client) => {
      const exists = await client.query("SELECT 1 FROM attachments WHERE id = $1", [attachmentId]);
      if (exists.rowCount) throw conflict("ATTACHMENT_ID_ALREADY_USED", "This attachment ID is already in use.");
      const conversationResult = await client.query<Row>(
        "SELECT * FROM conversations WHERE id = $1 FOR UPDATE",
        [conversationId],
      );
      const conversation = conversationResult.rows[0];
      if (!conversation) throw notFound("CONVERSATION_NOT_FOUND");
      const member = await client.query(
        "SELECT 1 FROM conversation_members WHERE conversation_id = $1 AND user_id = $2 AND member_status = 'ACTIVE'",
        [conversationId, actor.userId],
      );
      if (!member.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
      if (conversation.conversation_status !== "ACTIVE") {
        throw conflict("CONVERSATION_CLOSED", "This conversation is closed.");
      }
      if (Number(conversation.membership_version) !== request.membershipVersion) {
        throw conflict("MEMBERSHIP_VERSION_STALE", "Refresh group membership and encrypt the attachment again.");
      }
      if (request.expectedSize > this.maxAttachmentBytes) {
        throw badRequest("ATTACHMENT_TOO_LARGE", "The encrypted attachment exceeds the configured size limit.");
      }
      const protocolVersion = request.protocolVersion ?? 1;
      const requiredChunks = Math.ceil(request.expectedSize / this.maxChunkBytes);
      if (requiredChunks !== request.expectedChunkCount) {
        throw badRequest("ATTACHMENT_CHUNK_COUNT_INVALID", "The declared chunk count does not match the declared size.");
      }

      const memberUsers = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id = $1 AND member_status = 'ACTIVE'",
        [conversationId],
      );
      const memberIds = memberUsers.rows.map((row) => row.user_id);
      if (conversation.conversation_type === "DIRECT") {
        const friendUserId = memberIds.find((userId) => userId !== actor.userId);
        if (memberIds.length !== 2 || !friendUserId) throw forbidden("DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
        const friendship = await client.query(
          "SELECT 1 FROM friendships WHERE user_low_id = LEAST($1::uuid, $2::uuid) " +
          "AND user_high_id = GREATEST($1::uuid, $2::uuid) AND friendship_status = 'ACCEPTED' FOR SHARE",
          [actor.userId, friendUserId],
        );
        if (!friendship.rowCount) throw forbidden("DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
      }
      const devices = await client.query<{ id: string; user_id: string }>(
        "SELECT id, user_id FROM devices WHERE user_id = ANY($1::uuid[]) AND device_status = 'ACTIVE'",
        [memberIds],
      );
      const usersWithDevices = new Set(devices.rows.map((device) => device.user_id));
      if (!memberIds.every((id) => usersWithDevices.has(id))) {
        throw conflict("RECIPIENT_DEVICE_UNAVAILABLE", "A conversation member has no active encryption device.");
      }
      const envelopes = request.recipientEnvelopes || [];
      if (protocolVersion === 1) {
        if (conversation.conversation_type === "GROUP") {
          throw badRequest("GROUP_PROTOCOL_REQUIRED", "Group files must use the shared group key protocol.");
        }
        this.validateEnvelopes(envelopes, new Set(devices.rows.map((device) => device.id)));
      } else if (protocolVersion === 2) {
        if (envelopes.length !== 0) {
          throw badRequest("UNEXPECTED_ATTACHMENT_ENVELOPES", "Protocol version 2 attachments do not accept per-file key envelopes.");
        }
        const readiness = await client.query<{ expected: string; acknowledged: string; enveloped: string }>(
          "SELECT count(DISTINCT d.id)::text AS expected, count(DISTINCT a.device_id)::text AS acknowledged, " +
          "count(DISTINCT k.recipient_device_id)::text AS enveloped " +
          "FROM conversation_key_epochs e " +
          "JOIN conversation_members m ON m.conversation_id = e.conversation_id AND m.member_status = 'ACTIVE' " +
          "JOIN devices d ON d.user_id = m.user_id AND d.device_status = 'ACTIVE' " +
          "LEFT JOIN conversation_key_acks a ON a.conversation_id = e.conversation_id " +
          "AND a.membership_version = e.membership_version AND a.device_id = d.id " +
          "LEFT JOIN conversation_key_envelopes k ON k.conversation_id = e.conversation_id " +
          "AND k.membership_version = e.membership_version AND k.recipient_device_id = d.id " +
          "WHERE e.conversation_id = $1 AND e.membership_version = $2 " +
          "GROUP BY e.conversation_id, e.membership_version",
          [conversationId, request.membershipVersion],
        );
        const state = readiness.rows[0];
        const expected = Number(state?.expected || 0);
        const available = Number(conversation.conversation_type === "GROUP"
          ? state?.enveloped || 0 : state?.acknowledged || 0);
        if (expected === 0 || expected !== available) {
          throw conflict("CONVERSATION_KEYS_NOT_READY", conversation.conversation_type === "GROUP"
            ? "Chưa lưu đủ envelope khóa cho các thiết bị thành viên."
            : "Đang chờ các thiết bị thành viên lưu khóa an toàn.");
        }
      } else {
        if (conversation.conversation_type !== "DIRECT" || memberIds.length !== 2 || envelopes.length !== 0) {
          throw badRequest("DIRECT_PROTOCOL_REQUIRED", "Protocol version 3 is reserved for direct attachments.");
        }
        const keyCoverage = await client.query<{ expected: string; enveloped: string }>(
          "SELECT count(DISTINCT d.id)::text AS expected, count(DISTINCT k.recipient_device_id)::text AS enveloped " +
          "FROM conversation_key_epochs e " +
          "JOIN conversation_members m ON m.conversation_id = e.conversation_id AND m.member_status = 'ACTIVE' " +
          "JOIN devices d ON d.user_id = m.user_id AND d.device_status = 'ACTIVE' " +
          "LEFT JOIN conversation_key_envelopes k ON k.conversation_id = e.conversation_id " +
          "AND k.membership_version = e.membership_version AND k.recipient_device_id = d.id " +
          "WHERE e.conversation_id = $1 AND e.membership_version = $2 " +
          "GROUP BY e.conversation_id, e.membership_version",
          [conversationId, request.membershipVersion],
        );
        const state = keyCoverage.rows[0];
        if (!state || Number(state.expected) === 0 || Number(state.expected) !== Number(state.enveloped)) {
          throw conflict("CONVERSATION_KEYS_NOT_READY", "Chưa lưu đủ envelope khóa cho các thiết bị thành viên.");
        }
      }
      const totalHash = decodeExact(request.ciphertextSha256, 32, "ciphertextSha256");
      const now = new Date();
      await client.query(
        "INSERT INTO attachments (id, conversation_id, uploader_device_id, membership_version, expected_size, " +
        "expected_chunk_count, ciphertext_sha256, protocol_version, attachment_status, received_size, created_at) " +
        "VALUES ($1, $2, $3, $4, $5, $6, $7, $8, 'PENDING', 0, $9)",
        [attachmentId, conversationId, actor.deviceId, request.membershipVersion, request.expectedSize,
          request.expectedChunkCount, totalHash, protocolVersion, now],
      );
      for (const envelope of envelopes) {
        const decoded = this.decodeEnvelope(envelope);
        await client.query(
          "INSERT INTO attachment_key_envelopes (id, attachment_id, recipient_device_id, ephemeral_public_key, " +
          "hkdf_salt, nonce, encrypted_file_key, created_at) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)",
          [randomUUID(), attachmentId, envelope.recipientDeviceId.toLowerCase(), decoded.ephemeral,
            decoded.salt, decoded.nonce, decoded.key, now],
        );
      }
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
      const selected = await client.query<Row>(
        "SELECT * FROM attachments WHERE id = $1 FOR UPDATE",
        [attachmentId],
      );
      const attachment = selected.rows[0];
      if (!attachment) throw notFound("ATTACHMENT_NOT_FOUND");
      this.requireUploader(attachment, actor.deviceId);
      if (attachment.attachment_status !== "PENDING") {
        throw conflict("ATTACHMENT_NOT_UPLOADABLE", "This attachment is no longer accepting chunks.");
      }
      if (chunkIndex < 0 || chunkIndex >= Number(attachment.expected_chunk_count)) {
        throw badRequest("ATTACHMENT_CHUNK_INDEX_INVALID", "The chunk index is outside the attachment range.");
      }
      if (!Buffer.isBuffer(ciphertext) || ciphertext.length === 0 || ciphertext.length > this.maxChunkBytes) {
        throw badRequest("ATTACHMENT_CHUNK_SIZE_INVALID", "The encrypted chunk has an invalid size.");
      }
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
      const relativePath = "attachments/" + attachmentId + "/" + chunkIndex + ".bin";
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
      const selected = await client.query<Row>("SELECT * FROM attachments WHERE id = $1 FOR UPDATE", [attachmentId]);
      const attachment = selected.rows[0];
      if (!attachment) throw notFound("ATTACHMENT_NOT_FOUND");
      this.requireUploader(attachment, actor.deviceId);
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

  async manifest(actor: AuthenticatedActor, attachmentId: string): Promise<Record<string, unknown>> {
    const attachment = await this.loadAuthorizedAttachment(actor, attachmentId);
    if (Number(attachment.protocol_version) >= 2) {
      return {
        id: attachment.id,
        conversationId: attachment.conversation_id,
        uploaderDeviceId: attachment.uploader_device_id,
        membershipVersion: Number(attachment.membership_version),
        protocolVersion: Number(attachment.protocol_version),
        expectedSize: Number(attachment.expected_size),
        expectedChunkCount: Number(attachment.expected_chunk_count),
        ciphertextSha256: encodeBase64Url(Buffer.from(attachment.ciphertext_sha256 as Buffer)),
        recipientEnvelope: null,
      };
    }
    const envelope = await this.db.query<Row>(
      "SELECT ephemeral_public_key, hkdf_salt, nonce, encrypted_file_key " +
      "FROM attachment_key_envelopes WHERE attachment_id = $1 AND recipient_device_id = $2",
      [attachmentId, actor.deviceId],
    );
    const key = envelope.rows[0];
    if (!key) throw forbidden("ATTACHMENT_KEY_ACCESS_DENIED");
    return {
      id: attachment.id,
      conversationId: attachment.conversation_id,
      uploaderDeviceId: attachment.uploader_device_id,
      membershipVersion: Number(attachment.membership_version),
      protocolVersion: Number(attachment.protocol_version || 1),
      expectedSize: Number(attachment.expected_size),
      expectedChunkCount: Number(attachment.expected_chunk_count),
      ciphertextSha256: encodeBase64Url(Buffer.from(attachment.ciphertext_sha256 as Buffer)),
      recipientEnvelope: {
        ephemeralPublicKey: encodeBase64Url(Buffer.from(key.ephemeral_public_key as Buffer)),
        hkdfSalt: encodeBase64Url(Buffer.from(key.hkdf_salt as Buffer)),
        nonce: encodeBase64Url(Buffer.from(key.nonce as Buffer)),
        encryptedFileKey: encodeBase64Url(Buffer.from(key.encrypted_file_key as Buffer)),
      },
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
    const result = await this.db.query<Row>("SELECT * FROM attachments WHERE id = $1", [attachmentId]);
    const attachment = result.rows[0];
    if (!attachment) throw notFound("ATTACHMENT_NOT_FOUND");
    const member = await this.db.query<Row>(
      "SELECT joined_membership_version FROM conversation_members " +
      "WHERE conversation_id = $1 AND user_id = $2 AND member_status = 'ACTIVE'",
      [attachment.conversation_id, actor.userId],
    );
    if (!member.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
    if (attachment.attachment_status !== "READY") {
      throw conflict("ATTACHMENT_NOT_READY", "This attachment is not ready to download.");
    }
    if (Number(member.rows[0].joined_membership_version) > Number(attachment.membership_version)) {
      throw forbidden("ATTACHMENT_HISTORY_ACCESS_DENIED");
    }
    return attachment;
  }

  private validateEnvelopes(envelopes: AttachmentEnvelopeDto[], expected: Set<string>): void {
    const provided = new Set<string>();
    for (const envelope of envelopes) {
      const id = envelope.recipientDeviceId.toLowerCase();
      if (provided.has(id)) {
        throw badRequest("DUPLICATE_RECIPIENT_ENVELOPE", "Each recipient device must have exactly one envelope.");
      }
      provided.add(id);
    }
    if (provided.size !== expected.size || [...provided].some((id) => !expected.has(id))) {
      throw badRequest("RECIPIENT_ENVELOPES_MISMATCH", "Recipient envelopes do not match active conversation devices.");
    }
  }

  private decodeEnvelope(envelope: AttachmentEnvelopeDto): {
    ephemeral: Buffer; salt: Buffer; nonce: Buffer; key: Buffer;
  } {
    return {
      ephemeral: decodeBase64Url(envelope.ephemeralPublicKey, this.maxKeyEnvelopeBytes, "ephemeralPublicKey"),
      salt: decodeBase64Url(envelope.hkdfSalt, 128, "hkdfSalt"),
      nonce: decodeExact(envelope.nonce, 12, "envelopeNonce"),
      key: decodeBase64Url(envelope.encryptedFileKey, this.maxKeyEnvelopeBytes, "encryptedFileKey"),
    };
  }

  private requireUploader(attachment: Row, deviceId: string): void {
    if (String(attachment.uploader_device_id) !== deviceId) throw forbidden("ATTACHMENT_UPLOAD_NOT_OWNER");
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
