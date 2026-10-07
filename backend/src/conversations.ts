import {
  ArrayMaxSize,
  ArrayMinSize,
  IsArray,
  IsEnum,
  IsInt,
  IsIn,
  IsNotEmpty,
  IsOptional,
  IsString,
  IsUUID,
  MaxLength,
  Min,
  ValidateNested,
} from "class-validator";
import { Type } from "class-transformer";
import {
  Body,
  Controller,
  Delete,
  Get,
  HttpCode,
  HttpStatus,
  Injectable,
  Param,
  ParseUUIDPipe,
  Post,
  Query,
  Req,
  UseGuards,
} from "@nestjs/common";
import { Request } from "express";
import { randomUUID } from "node:crypto";
import { QueryResult, QueryResultRow } from "pg";
import { DatabaseService } from "./database";
import {
  AuthenticatedActor,
  badRequest,
  conflict,
  decodeBase64Url,
  decodeExact,
  forbidden,
  notFound,
  requestActor,
  unauthorized,
} from "./common";
import { AuthGuard } from "./auth.service";
import { RealtimeService } from "./realtime";

enum ConversationType {
  DIRECT = "DIRECT",
  GROUP = "GROUP",
}

enum PacketKind {
  TEXT = "TEXT",
  SYSTEM = "SYSTEM",
  ATTACHMENT = "ATTACHMENT",
}

export class CreateConversationDto {
  @IsEnum(ConversationType)
  type!: ConversationType;

  @IsOptional()
  @IsString()
  @MaxLength(120)
  title?: string;

  @IsArray()
  @ArrayMinSize(1)
  @ArrayMaxSize(9)
  @IsUUID(undefined, { each: true })
  memberUserIds!: string[];
}

export class RecipientEnvelopeDto {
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
  encryptedContentKey!: string;
}

export class SendMessageDto {
  @IsUUID()
  clientMessageId!: string;

  @IsInt()
  @Min(1)
  membershipVersion!: number;

  @IsInt()
  @IsIn([1, 2])
  protocolVersion!: number;

  @IsEnum(PacketKind)
  packetKind!: PacketKind;

  @IsString()
  @IsNotEmpty()
  @MaxLength(128)
  nonce!: string;

  @IsString()
  @IsNotEmpty()
  @MaxLength(400000)
  ciphertext!: string;

  @IsOptional()
  @IsArray()
  @ArrayMaxSize(50)
  @ValidateNested({ each: true })
  @Type(() => RecipientEnvelopeDto)
  recipientEnvelopes!: RecipientEnvelopeDto[];

  @IsOptional()
  @IsArray()
  @ArrayMaxSize(5)
  @IsUUID(undefined, { each: true })
  attachmentIds?: string[];
}

export class CreateConversationKeyEpochDto {
  @IsInt()
  @Min(1)
  membershipVersion!: number;

  @IsUUID()
  epochId!: string;

  @IsArray()
  @ArrayMinSize(1)
  @ArrayMaxSize(50)
  @ValidateNested({ each: true })
  @Type(() => RecipientEnvelopeDto)
  recipientEnvelopes!: RecipientEnvelopeDto[];
}

interface Row extends Record<string, unknown> {
  id?: string;
  conversation_id?: string;
  user_id?: string;
  member_status?: string;
  member_role?: string;
  conversation_type?: string;
  conversation_status?: string;
  owner_user_id?: string;
  membership_version?: string | number;
  sequence_number?: string | number;
  [key: string]: unknown;
}

interface QueryExecutor {
  query<T extends QueryResultRow = QueryResultRow>(
    text: string,
    values?: unknown[],
  ): Promise<QueryResult<T>>;
}

interface EnvelopeRow extends Record<string, unknown> {
  recipient_device_id: string;
  ephemeral_public_key: Buffer;
  hkdf_salt: Buffer;
  nonce: Buffer;
  encrypted_content_key: Buffer;
}

@Injectable()
export class ConversationService {
  constructor(
    private readonly db: DatabaseService,
    private readonly realtime: RealtimeService,
  ) {}

  async create(actor: AuthenticatedActor, request: CreateConversationDto): Promise<Record<string, unknown>> {
    const requested = request.memberUserIds.map((id) => id.toLowerCase());
    if (new Set(requested).size !== requested.length || requested.includes(actor.userId)) {
      throw badRequest("INVALID_CONVERSATION_MEMBERS", "Members must be unique and must not include the owner.");
    }
    return this.db.tx(async (client) => {
      for (const userId of requested) {
        await this.requireActiveUser(client, userId);
        if (!(await this.areAcceptedFriends(client, actor.userId, userId))) {
          throw forbidden("CONVERSATION_MEMBER_NOT_A_FRIEND");
        }
      }
      if (request.type === ConversationType.DIRECT) {
        if (requested.length !== 1) {
          throw badRequest("DIRECT_CONVERSATION_REQUIRES_ONE_RECIPIENT", "A direct conversation requires exactly one recipient.");
        }
        const [low, high] = this.orderedPair(actor.userId, requested[0]);
        await client.query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", ["direct:" + low + ":" + high]);
        const existing = await client.query<Row>(
          "SELECT * FROM conversations WHERE direct_user_low_id = $1 AND direct_user_high_id = $2",
          [low, high],
        );
        if (existing.rows[0]) return this.response(client, existing.rows[0]);
        const id = randomUUID();
        await client.query(
          "INSERT INTO conversations (id, conversation_type, owner_user_id, direct_user_low_id, direct_user_high_id) " +
          "VALUES ($1, 'DIRECT', $2, $3, $4)",
          [id, actor.userId, low, high],
        );
        await this.insertMember(client, id, actor.userId, "OWNER", 1);
        await this.insertMember(client, id, requested[0], "MEMBER", 1);
        const result = await client.query<Row>("SELECT * FROM conversations WHERE id = $1", [id]);
        return this.response(client, result.rows[0]);
      }
      if (request.type !== ConversationType.GROUP || requested.length === 0) {
        throw badRequest("INVALID_GROUP_MEMBERS", "A group requires at least one other member.");
      }
      const title = (request.title || "").trim();
      if (!title) throw badRequest("GROUP_TITLE_REQUIRED", "A group name is required.");
      const id = randomUUID();
      await client.query(
        "INSERT INTO conversations (id, conversation_type, title, owner_user_id) VALUES ($1, 'GROUP', $2, $3)",
        [id, title, actor.userId],
      );
      await this.insertMember(client, id, actor.userId, "OWNER", 1);
      for (const userId of requested) await this.insertMember(client, id, userId, "MEMBER", 1);
      const result = await client.query<Row>("SELECT * FROM conversations WHERE id = $1", [id]);
      return this.response(client, result.rows[0]);
    });
  }

  async list(actor: AuthenticatedActor): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT c.* FROM conversations c JOIN conversation_members m ON m.conversation_id = c.id " +
      "WHERE m.user_id = $1 AND m.member_status = 'ACTIVE' ORDER BY c.updated_at DESC",
      [actor.userId],
    );
    if (result.rows.length === 0) return [];
    const latestMessages = await this.latestMessagePreviews(actor, result.rows.map((row) => String(row.id)));
    return Promise.all(result.rows.map(async (conversation) => {
      const response = await this.response(this.db, conversation);
      response.latestMessage = latestMessages.get(String(conversation.id)) ?? null;
      return response;
    }));
  }

  private async latestMessagePreviews(
    actor: AuthenticatedActor,
    conversationIds: string[],
  ): Promise<Map<string, Record<string, unknown>>> {
    const latest = await this.db.query<Row>(
      "SELECT DISTINCT ON (message.conversation_id) message.*, sender.user_id AS sender_user_id " +
      "FROM encrypted_messages message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      "JOIN conversation_members conversation_member ON conversation_member.conversation_id = message.conversation_id " +
      "AND conversation_member.user_id = $1 AND conversation_member.member_status = 'ACTIVE' " +
      "WHERE message.conversation_id = ANY($2::uuid[]) " +
      "AND message.membership_version >= conversation_member.joined_membership_version " +
      "ORDER BY message.conversation_id, message.sequence_number DESC",
      [actor.userId, conversationIds],
    );
    if (latest.rows.length === 0) return new Map();

    const messageIds = latest.rows.map((message) => String(message.id));
    const [envelopes, attachments] = await Promise.all([
      this.db.query<EnvelopeRow>(
        "SELECT message_id, recipient_device_id, ephemeral_public_key, hkdf_salt, nonce, encrypted_content_key " +
        "FROM message_key_envelopes WHERE message_id = ANY($1::uuid[]) AND recipient_device_id = $2",
        [messageIds, actor.deviceId],
      ),
      this.db.query<{ message_id: string; attachment_id: string }>(
        "SELECT message_id, attachment_id FROM message_attachments WHERE message_id = ANY($1::uuid[])",
        [messageIds],
      ),
    ]);
    const envelopeByMessage = new Map(envelopes.rows.map((envelope) => [String(envelope.message_id), envelope]));
    const attachmentsByMessage = new Map<string, string[]>();
    for (const item of attachments.rows) {
      const list = attachmentsByMessage.get(item.message_id) || [];
      list.push(item.attachment_id);
      attachmentsByMessage.set(item.message_id, list);
    }
    return new Map(latest.rows.map((message) => [
      String(message.conversation_id),
      this.messageResponse(
        message,
        envelopeByMessage.get(String(message.id)),
        attachmentsByMessage.get(String(message.id)) || [],
        String(message.sender_user_id),
      ),
    ]));
  }

  async addMember(actor: AuthenticatedActor, conversationId: string, userId: string): Promise<Record<string, unknown>> {
    userId = userId.toLowerCase();
    return this.db.tx(async (client) => {
      const conversation = await this.lockConversation(client, conversationId);
      await this.requireGroupOwner(client, conversation, actor.userId);
      if (userId === actor.userId) throw badRequest("OWNER_ALREADY_A_MEMBER", "The owner is already a member.");
      await this.requireActiveUser(client, userId);
      if (!(await this.areAcceptedFriends(client, actor.userId, userId))) {
        throw forbidden("CONVERSATION_MEMBER_NOT_A_FRIEND");
      }
      const selectedMember = await client.query<Row>(
        "SELECT * FROM conversation_members WHERE conversation_id = $1 AND user_id = $2 FOR UPDATE",
        [conversationId, userId],
      );
      const member = selectedMember.rows[0];
      if (member?.member_status === "ACTIVE") {
        throw conflict("MEMBER_ALREADY_ACTIVE", "This member already belongs to the group.");
      }
      const nextVersion = Number(conversation.membership_version) + 1;
      await client.query(
        "UPDATE conversations SET membership_version = $1, updated_at = now() WHERE id = $2",
        [nextVersion, conversationId],
      );
      if (member) {
        await client.query(
          "UPDATE conversation_members SET member_status = 'ACTIVE', member_role = 'MEMBER', " +
          "joined_membership_version = $1, left_membership_version = NULL, updated_at = now() " +
          "WHERE conversation_id = $2 AND user_id = $3",
          [nextVersion, conversationId, userId],
        );
      } else {
        await this.insertMember(client, conversationId, userId, "MEMBER", nextVersion);
      }
      const latest = await client.query<Row>("SELECT * FROM conversations WHERE id = $1", [conversationId]);
      return this.response(client, latest.rows[0]);
    });
  }

  async removeMember(actor: AuthenticatedActor, conversationId: string, userId: string): Promise<Record<string, unknown>> {
    userId = userId.toLowerCase();
    return this.db.tx(async (client) => {
      const conversation = await this.lockConversation(client, conversationId);
      await this.requireGroupOwner(client, conversation, actor.userId);
      if (userId === actor.userId) {
        throw badRequest("OWNER_CANNOT_REMOVE_SELF", "Close the group instead of removing its owner.");
      }
      const memberResult = await client.query<Row>(
        "SELECT * FROM conversation_members WHERE conversation_id = $1 AND user_id = $2 " +
        "AND member_status = 'ACTIVE' FOR UPDATE",
        [conversationId, userId],
      );
      const member = memberResult.rows[0];
      if (!member) throw notFound("ACTIVE_MEMBER_NOT_FOUND");
      const nextVersion = Number(conversation.membership_version) + 1;
      await client.query(
        "UPDATE conversations SET membership_version = $1, updated_at = now() WHERE id = $2",
        [nextVersion, conversationId],
      );
      await client.query(
        "UPDATE conversation_members SET member_status = 'REMOVED', left_membership_version = $1, updated_at = now() " +
        "WHERE conversation_id = $2 AND user_id = $3",
        [nextVersion, conversationId, userId],
      );
      const latest = await client.query<Row>("SELECT * FROM conversations WHERE id = $1", [conversationId]);
      return this.response(client, latest.rows[0]);
    });
  }

  async close(actor: AuthenticatedActor, conversationId: string): Promise<void> {
    await this.db.tx(async (client) => {
      const conversation = await this.lockConversation(client, conversationId);
      await this.requireGroupOwner(client, conversation, actor.userId);
      await client.query(
        "UPDATE conversations SET conversation_status = 'CLOSED', updated_at = now() WHERE id = $1",
        [conversationId],
      );
    });
  }

  async recipientDevices(actor: AuthenticatedActor, conversationId: string): Promise<Array<Record<string, unknown>>> {
    const member = await this.db.query(
      "SELECT 1 FROM conversation_members WHERE conversation_id = $1 AND user_id = $2 AND member_status = 'ACTIVE'",
      [conversationId, actor.userId],
    );
    if (!member.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
    const result = await this.db.query<Row>(
      "SELECT d.id AS device_id, d.user_id, d.key_version, d.fingerprint, d.agreement_public_key, " +
      "d.signing_public_key, d.public_key_signature " +
      "FROM devices d JOIN conversation_members m ON m.user_id = d.user_id " +
      "WHERE m.conversation_id = $1 AND m.member_status = 'ACTIVE' AND d.device_status = 'ACTIVE' " +
      "ORDER BY d.user_id, d.id",
      [conversationId],
    );
    return result.rows.map((row) => ({
      deviceId: row.device_id,
      userId: row.user_id,
      keyVersion: Number(row.key_version),
      fingerprint: row.fingerprint,
      agreementPublicKey: Buffer.from(row.agreement_public_key as Buffer).toString("base64url"),
      signingPublicKey: Buffer.from(row.signing_public_key as Buffer).toString("base64url"),
      publicKeySignature: Buffer.from(row.public_key_signature as Buffer).toString("base64url"),
    }));
  }

  async createKeyEpoch(
    actor: AuthenticatedActor,
    conversationId: string,
    request: CreateConversationKeyEpochDto,
  ): Promise<Record<string, unknown>> {
    return this.db.tx(async (client) => {
      const conversation = await this.lockConversation(client, conversationId);
      if (conversation.conversation_status !== "ACTIVE") {
        throw conflict("CONVERSATION_CLOSED", "Cannot set up a key for a closed conversation.");
      }
      if (Number(conversation.membership_version) !== request.membershipVersion) {
        throw conflict("MEMBERSHIP_VERSION_STALE", "Thành viên đã thay đổi. Hãy thiết lập lại khóa.");
      }
      await this.activeMember(client, conversationId, actor.userId);
      const existing = await client.query<Row>(
        "SELECT epoch_id FROM conversation_key_epochs WHERE conversation_id = $1 AND membership_version = $2 FOR UPDATE",
        [conversationId, request.membershipVersion],
      );
      if (existing.rowCount) throw conflict("CONVERSATION_KEY_ALREADY_SET", "Khóa cho phiên thành viên này đã được thiết lập.");
      const devices = await client.query<{ id: string }>(
        "SELECT d.id FROM devices d JOIN conversation_members m ON m.user_id = d.user_id " +
        "WHERE m.conversation_id = $1 AND m.member_status = 'ACTIVE' AND d.device_status = 'ACTIVE' " +
        "ORDER BY d.id",
        [conversationId],
      );
      const expected = new Set(devices.rows.map((row) => row.id));
      this.validateEnvelopeRecipients(request.recipientEnvelopes, expected);
      const now = new Date();
      await client.query(
        "INSERT INTO conversation_key_epochs (conversation_id, membership_version, epoch_id, created_by_device_id, created_at) " +
        "VALUES ($1, $2, $3, $4, $5)",
        [conversationId, request.membershipVersion, request.epochId.toLowerCase(), actor.deviceId, now],
      );
      for (const envelope of request.recipientEnvelopes) {
        const stored = this.decodeEnvelope(envelope);
        if (stored.salt.length !== 32 || stored.key.length !== 48) {
          throw badRequest("CONVERSATION_KEY_ENVELOPE_INVALID", "The conversation key envelope is invalid.");
        }
        await client.query(
          "INSERT INTO conversation_key_envelopes (conversation_id, membership_version, recipient_device_id, " +
          "sender_device_id, ephemeral_public_key, hkdf_salt, nonce, encrypted_conversation_key, created_at) " +
          "VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)",
          [conversationId, request.membershipVersion, envelope.recipientDeviceId.toLowerCase(), actor.deviceId,
            stored.ephemeral, stored.salt, stored.nonce, stored.key, now],
        );
      }
      return { conversationId, membershipVersion: request.membershipVersion, epochId: request.epochId.toLowerCase() };
    });
  }

  async keyEnvelope(
    actor: AuthenticatedActor,
    conversationId: string,
    membershipVersion: number,
  ): Promise<Record<string, unknown>> {
    const result = await this.db.query<Row>(
      "SELECT e.epoch_id, e.membership_version, k.sender_device_id, k.ephemeral_public_key, k.hkdf_salt, k.nonce, " +
      "k.encrypted_conversation_key FROM conversation_key_epochs e " +
      "JOIN conversation_key_envelopes k ON k.conversation_id = e.conversation_id " +
      "AND k.membership_version = e.membership_version " +
      "JOIN conversation_members m ON m.conversation_id = e.conversation_id AND m.user_id = $3 " +
      "WHERE e.conversation_id = $1 AND e.membership_version = $2 AND k.recipient_device_id = $4 " +
      "AND m.joined_membership_version <= e.membership_version " +
      "AND (m.left_membership_version IS NULL OR m.left_membership_version > e.membership_version) " +
      "AND (m.member_status = 'ACTIVE' OR m.left_membership_version > e.membership_version)",
      [conversationId, membershipVersion, actor.userId, actor.deviceId],
    );
    const row = result.rows[0];
    if (!row) throw notFound("CONVERSATION_KEY_ENVELOPE_NOT_FOUND");
    return {
      conversationId,
      membershipVersion: Number(row.membership_version),
      epochId: row.epoch_id,
      senderDeviceId: row.sender_device_id,
      recipientEnvelope: {
        recipientDeviceId: actor.deviceId,
        ...this.envelopeResponse({
        recipient_device_id: actor.deviceId,
        ephemeral_public_key: row.ephemeral_public_key as Buffer,
        hkdf_salt: row.hkdf_salt as Buffer,
        nonce: row.nonce as Buffer,
        encrypted_content_key: row.encrypted_conversation_key as Buffer,
        }),
      },
    };
  }

  async acknowledgeKeyEpoch(actor: AuthenticatedActor, conversationId: string, membershipVersion: number): Promise<void> {
    await this.db.tx(async (client) => {
      const envelope = await client.query(
        "SELECT 1 FROM conversation_key_envelopes WHERE conversation_id = $1 AND membership_version = $2 " +
        "AND recipient_device_id = $3",
        [conversationId, membershipVersion, actor.deviceId],
      );
      if (!envelope.rowCount) throw forbidden("CONVERSATION_KEY_ENVELOPE_NOT_FOUND");
      await client.query(
        "INSERT INTO conversation_key_acks (conversation_id, membership_version, device_id, acknowledged_at) " +
        "VALUES ($1, $2, $3, now()) ON CONFLICT (conversation_id, membership_version, device_id) " +
        "DO UPDATE SET acknowledged_at = EXCLUDED.acknowledged_at",
        [conversationId, membershipVersion, actor.deviceId],
      );
    });
  }

  async send(
    actor: AuthenticatedActor,
    conversationId: string,
    request: SendMessageDto,
  ): Promise<Record<string, unknown>> {
    const outcome = await this.db.tx(async (client) => {
      const device = await client.query(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'ACTIVE' FOR UPDATE",
        [actor.deviceId, actor.userId],
      );
      if (!device.rowCount) throw unauthorized();
      const existingResult = await client.query<Row>(
        "SELECT * FROM encrypted_messages WHERE sender_device_id = $1 AND client_message_id = $2",
        [actor.deviceId, request.clientMessageId.toLowerCase()],
      );
      const existing = existingResult.rows[0];
      if (existing) {
        if (String(existing.conversation_id) !== conversationId) {
          throw conflict("CLIENT_MESSAGE_ID_REUSED", "This client message ID was already used in another conversation.");
        }
        const attachmentResult = await client.query<{ attachment_id: string }>(
          "SELECT attachment_id FROM message_attachments WHERE message_id = $1",
          [existing.id],
        );
        const ownEnvelope = await client.query<EnvelopeRow>(
          "SELECT recipient_device_id, ephemeral_public_key, hkdf_salt, nonce, encrypted_content_key " +
          "FROM message_key_envelopes WHERE message_id = $1 AND recipient_device_id = $2",
          [existing.id, actor.deviceId],
        );
        return {
          response: this.messageResponse(
            existing,
            ownEnvelope.rows[0],
            attachmentResult.rows.map((row) => row.attachment_id),
            actor.userId,
          ),
          event: undefined,
        };
      }

      const conversation = await this.lockConversation(client, conversationId);
      const viewer = await this.activeMember(client, conversationId, actor.userId);
      if (conversation.conversation_status !== "ACTIVE") {
        throw conflict("CONVERSATION_CLOSED", "This conversation is closed.");
      }
      if (Number(conversation.membership_version) !== request.membershipVersion) {
        throw conflict("MEMBERSHIP_VERSION_STALE", "Refresh group membership and encrypt the message again.");
      }
      const memberResult = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id = $1 AND member_status = 'ACTIVE'",
        [conversationId],
      );
      const memberIds = memberResult.rows.map((row) => row.user_id);
      const deviceResult = await client.query<{ id: string; user_id: string }>(
        "SELECT id, user_id FROM devices WHERE user_id = ANY($1::uuid[]) AND device_status = 'ACTIVE'",
        [memberIds],
      );
      const usersWithDevices = new Set(deviceResult.rows.map((row) => row.user_id));
      if (!memberIds.every((id) => usersWithDevices.has(id))) {
        throw conflict("RECIPIENT_DEVICE_UNAVAILABLE", "A conversation member has no active encryption device.");
      }
      const envelopes = request.recipientEnvelopes || [];
      if (request.protocolVersion === 1) {
        const expectedDevices = new Set(deviceResult.rows.map((row) => row.id));
        this.validateEnvelopeRecipients(envelopes, expectedDevices);
      } else {
        if (envelopes.length !== 0) {
          throw badRequest("UNEXPECTED_MESSAGE_ENVELOPES", "Protocol version 2 messages do not accept per-message key envelopes.");
        }
        const readiness = await client.query<{ expected: string; acknowledged: string }>(
          "SELECT count(DISTINCT d.id)::text AS expected, count(DISTINCT a.device_id)::text AS acknowledged " +
          "FROM conversation_key_epochs e " +
          "JOIN conversation_members m ON m.conversation_id = e.conversation_id AND m.member_status = 'ACTIVE' " +
          "JOIN devices d ON d.user_id = m.user_id AND d.device_status = 'ACTIVE' " +
          "LEFT JOIN conversation_key_acks a ON a.conversation_id = e.conversation_id " +
          "AND a.membership_version = e.membership_version AND a.device_id = d.id " +
          "WHERE e.conversation_id = $1 AND e.membership_version = $2 " +
          "GROUP BY e.conversation_id, e.membership_version",
          [conversationId, request.membershipVersion],
        );
        const state = readiness.rows[0];
        if (!state || Number(state.expected) === 0 || Number(state.expected) !== Number(state.acknowledged)) {
          throw conflict("CONVERSATION_KEYS_NOT_READY", "Đang chờ các thiết bị thành viên lưu khóa an toàn.");
        }
      }
      const attachmentIds = (request.attachmentIds || []).map((id) => id.toLowerCase());
      await this.validateAttachments(
        client, attachmentIds, conversationId, actor.deviceId, request.membershipVersion, request.packetKind,
      );
      const nonce = decodeExact(request.nonce, 12, "nonce");
      const ciphertext = decodeBase64Url(request.ciphertext, 262144, "ciphertext");
      const messageId = randomUUID();
      const sequence = Number(conversation.next_sequence);
      const now = new Date();
      await client.query(
        "UPDATE conversations SET next_sequence = next_sequence + 1, updated_at = $1 WHERE id = $2",
        [now, conversationId],
      );
      await client.query(
        "INSERT INTO encrypted_messages (id, conversation_id, sender_device_id, client_message_id, membership_version, " +
        "sequence_number, protocol_version, packet_kind, nonce, ciphertext, created_at) " +
        "VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11)",
        [messageId, conversationId, actor.deviceId, request.clientMessageId.toLowerCase(),
          request.membershipVersion, sequence, request.protocolVersion, request.packetKind, nonce, ciphertext, now],
      );
      let senderEnvelope: EnvelopeRow | undefined;
      for (const envelope of envelopes) {
        const stored = this.decodeEnvelope(envelope);
        await client.query(
          "INSERT INTO message_key_envelopes (id, message_id, recipient_device_id, ephemeral_public_key, " +
          "hkdf_salt, nonce, encrypted_content_key, created_at) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)",
          [randomUUID(), messageId, envelope.recipientDeviceId.toLowerCase(), stored.ephemeral, stored.salt,
            stored.nonce, stored.key, now],
        );
        if (envelope.recipientDeviceId.toLowerCase() === actor.deviceId) {
          senderEnvelope = {
            recipient_device_id: actor.deviceId,
            ephemeral_public_key: stored.ephemeral,
            hkdf_salt: stored.salt,
            nonce: stored.nonce,
            encrypted_content_key: stored.key,
          };
        }
      }
      for (const attachmentId of attachmentIds) {
        await client.query(
          "INSERT INTO message_attachments (message_id, attachment_id) VALUES ($1, $2)",
          [messageId, attachmentId],
        );
      }
      const recipients = memberIds.filter((id) => id !== actor.userId);
      return {
        response: {
          id: messageId,
          clientMessageId: request.clientMessageId.toLowerCase(),
          senderDeviceId: actor.deviceId,
          senderUserId: actor.userId,
          membershipVersion: request.membershipVersion,
          sequenceNumber: sequence,
          protocolVersion: request.protocolVersion,
          packetKind: request.packetKind,
          nonce: nonce.toString("base64url"),
          ciphertext: ciphertext.toString("base64url"),
          createdAt: now.toISOString(),
          recipientEnvelope: senderEnvelope ? this.envelopeResponse(senderEnvelope) : null,
          attachmentIds,
        },
        event: { messageId, conversationId, recipients },
      };
    });
    if (outcome.event) {
      this.realtime.publishMessage(outcome.event.messageId, outcome.event.conversationId, outcome.event.recipients);
    }
    return outcome.response;
  }

  async messagesAfter(
    actor: AuthenticatedActor,
    conversationId: string,
    after: number,
  ): Promise<Array<Record<string, unknown>>> {
    const member = await this.activeMember(this.db, conversationId, actor.userId);
    const messages = await this.db.query<Row>(
      "SELECT message.*, sender.user_id AS sender_user_id FROM encrypted_messages message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      "WHERE message.conversation_id = $1 AND message.sequence_number > $2 " +
      "AND message.membership_version >= $3 " +
      "ORDER BY message.sequence_number ASC LIMIT 100",
      [conversationId, after, member.joined_membership_version],
    );
    return this.serializeMessages(actor, messages.rows);
  }

  async latestMessages(
    actor: AuthenticatedActor,
    conversationId: string,
    limit: number,
  ): Promise<Array<Record<string, unknown>>> {
    const member = await this.activeMember(this.db, conversationId, actor.userId);
    const messages = await this.db.query<Row>(
      "SELECT message.*, sender.user_id AS sender_user_id FROM encrypted_messages message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      "WHERE message.conversation_id = $1 AND message.membership_version >= $2 " +
      "ORDER BY message.sequence_number DESC LIMIT $3",
      [conversationId, member.joined_membership_version, limit],
    );
    return this.serializeMessages(actor, [...messages.rows].reverse());
  }

  async messagesBefore(
    actor: AuthenticatedActor,
    conversationId: string,
    before: number,
    limit: number,
  ): Promise<Array<Record<string, unknown>>> {
    const member = await this.activeMember(this.db, conversationId, actor.userId);
    const messages = await this.db.query<Row>(
      "SELECT message.*, sender.user_id AS sender_user_id FROM encrypted_messages message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      "WHERE message.conversation_id = $1 AND message.sequence_number < $2 " +
      "AND message.membership_version >= $3 " +
      "ORDER BY message.sequence_number DESC LIMIT $4",
      [conversationId, before, member.joined_membership_version, limit],
    );
    return this.serializeMessages(actor, [...messages.rows].reverse());
  }

  private async serializeMessages(
    actor: AuthenticatedActor,
    messages: Row[],
  ): Promise<Array<Record<string, unknown>>> {
    if (messages.length === 0) return [];
    const ids = messages.map((message) => message.id);
    const [envelopes, attachments] = await Promise.all([
      this.db.query<EnvelopeRow>(
        "SELECT message_id, recipient_device_id, ephemeral_public_key, hkdf_salt, nonce, encrypted_content_key " +
        "FROM message_key_envelopes WHERE message_id = ANY($1::uuid[]) AND recipient_device_id = $2",
        [ids, actor.deviceId],
      ),
      this.db.query<{ message_id: string; attachment_id: string }>(
        "SELECT message_id, attachment_id FROM message_attachments WHERE message_id = ANY($1::uuid[])",
        [ids],
      ),
    ]);
    const envelopeByMessage = new Map(envelopes.rows.map((envelope) => [String(envelope.message_id), envelope]));
    const attachmentsByMessage = new Map<string, string[]>();
    for (const item of attachments.rows) {
      const list = attachmentsByMessage.get(item.message_id) || [];
      list.push(item.attachment_id);
      attachmentsByMessage.set(item.message_id, list);
    }
    return messages.map((message) => this.messageResponse(
      message,
      envelopeByMessage.get(String(message.id)),
      attachmentsByMessage.get(String(message.id)) || [],
      String(message.sender_user_id),
    ));
  }

  private async validateAttachments(
    client: QueryExecutor,
    ids: string[],
    conversationId: string,
    uploaderDeviceId: string,
    membershipVersion: number,
    packetKind: PacketKind,
  ): Promise<void> {
    if (new Set(ids).size !== ids.length) {
      throw badRequest("DUPLICATE_MESSAGE_ATTACHMENT", "Each attachment can only be linked once.");
    }
    if (ids.length === 0) {
      if (packetKind === PacketKind.ATTACHMENT) {
        throw badRequest("ATTACHMENT_PACKET_REQUIRES_FILE", "An attachment packet requires at least one ready attachment.");
      }
      return;
    }
    if (packetKind !== PacketKind.ATTACHMENT) {
      throw badRequest("ATTACHMENT_PACKET_KIND_REQUIRED", "Messages with attachments must use the ATTACHMENT packet kind.");
    }
    const result = await client.query<Row>(
      "SELECT id, conversation_id, uploader_device_id, membership_version, attachment_status " +
      "FROM attachments WHERE id = ANY($1::uuid[])",
      [ids],
    );
    if (result.rows.length !== ids.length) throw notFound("ATTACHMENT_NOT_FOUND");
    for (const attachment of result.rows) {
      if (attachment.attachment_status !== "READY" ||
          String(attachment.conversation_id) !== conversationId ||
          String(attachment.uploader_device_id) !== uploaderDeviceId ||
          Number(attachment.membership_version) !== membershipVersion) {
        throw badRequest(
          "ATTACHMENT_NOT_SENDABLE",
          "Every attachment must be ready and encrypted for this conversation membership.",
        );
      }
    }
  }

  private validateEnvelopeRecipients(envelopes: RecipientEnvelopeDto[], expected: Set<string>): void {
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

  private decodeEnvelope(envelope: RecipientEnvelopeDto): {
    ephemeral: Buffer; salt: Buffer; nonce: Buffer; key: Buffer;
  } {
    return {
      ephemeral: decodeBase64Url(envelope.ephemeralPublicKey, 2048, "ephemeralPublicKey"),
      salt: decodeBase64Url(envelope.hkdfSalt, 128, "hkdfSalt"),
      nonce: decodeExact(envelope.nonce, 12, "envelopeNonce"),
      key: decodeBase64Url(envelope.encryptedContentKey, 2048, "encryptedContentKey"),
    };
  }

  private envelopeResponse(envelope: EnvelopeRow): Record<string, string> {
    return {
      ephemeralPublicKey: Buffer.from(envelope.ephemeral_public_key).toString("base64url"),
      hkdfSalt: Buffer.from(envelope.hkdf_salt).toString("base64url"),
      nonce: Buffer.from(envelope.nonce).toString("base64url"),
      encryptedContentKey: Buffer.from(envelope.encrypted_content_key).toString("base64url"),
    };
  }

  private messageResponse(
    message: Row,
    envelope: EnvelopeRow | undefined,
    attachmentIds: string[],
    senderUserId: string,
  ): Record<string, unknown> {
    return {
      id: message.id,
      clientMessageId: message.client_message_id,
      senderDeviceId: message.sender_device_id,
      senderUserId,
      membershipVersion: Number(message.membership_version),
      sequenceNumber: Number(message.sequence_number),
      protocolVersion: Number(message.protocol_version),
      packetKind: message.packet_kind,
      nonce: Buffer.from(message.nonce as Buffer).toString("base64url"),
      ciphertext: Buffer.from(message.ciphertext as Buffer).toString("base64url"),
      createdAt: new Date(String(message.created_at)).toISOString(),
      recipientEnvelope: envelope ? this.envelopeResponse(envelope) : null,
      attachmentIds,
    };
  }

  private async requireGroupOwner(client: QueryExecutor, conversation: Row, userId: string): Promise<void> {
    if (conversation.conversation_type !== "GROUP") {
      throw badRequest("GROUP_ACTION_REQUIRES_GROUP", "This action is only available for groups.");
    }
    const member = await client.query(
      "SELECT 1 FROM conversation_members WHERE conversation_id = $1 AND user_id = $2 " +
      "AND member_status = 'ACTIVE' AND member_role = 'OWNER'",
      [conversation.id, userId],
    );
    if (!member.rowCount) throw forbidden("GROUP_OWNER_REQUIRED");
  }

  private async activeMember(client: QueryExecutor, conversationId: string, userId: string): Promise<Row> {
    const result = await client.query<Row>(
      "SELECT joined_membership_version FROM conversation_members " +
      "WHERE conversation_id = $1 AND user_id = $2 AND member_status = 'ACTIVE'",
      [conversationId, userId],
    );
    if (!result.rows[0]) throw forbidden("CONVERSATION_ACCESS_DENIED");
    return result.rows[0];
  }

  private async lockConversation(client: QueryExecutor, conversationId: string): Promise<Row> {
    const result = await client.query<Row>("SELECT * FROM conversations WHERE id = $1 FOR UPDATE", [conversationId]);
    if (!result.rows[0]) throw notFound("CONVERSATION_NOT_FOUND");
    return result.rows[0];
  }

  private async requireActiveUser(client: QueryExecutor, userId: string): Promise<void> {
    const result = await client.query(
      "SELECT 1 FROM user_accounts WHERE id = $1 AND account_status = 'ACTIVE'",
      [userId],
    );
    if (!result.rowCount) throw notFound("ACTIVE_USER_NOT_FOUND");
  }

  private async areAcceptedFriends(client: QueryExecutor, first: string, second: string): Promise<boolean> {
    const [low, high] = this.orderedPair(first, second);
    const result = await client.query(
      "SELECT 1 FROM friendships WHERE user_low_id = $1 AND user_high_id = $2 AND friendship_status = 'ACCEPTED'",
      [low, high],
    );
    return !!result.rowCount;
  }

  private orderedPair(first: string, second: string): [string, string] {
    return first.localeCompare(second) <= 0 ? [first, second] : [second, first];
  }

  private async insertMember(
    client: QueryExecutor,
    conversationId: string,
    userId: string,
    role: "OWNER" | "MEMBER",
    version: number,
  ): Promise<void> {
    await client.query(
      "INSERT INTO conversation_members (conversation_id, user_id, member_role, member_status, joined_membership_version) " +
      "VALUES ($1, $2, $3, 'ACTIVE', $4)",
      [conversationId, userId, role, version],
    );
  }

  private async response(client: QueryExecutor, conversation: Row): Promise<Record<string, unknown>> {
    const result = await client.query<Row>(
      "SELECT conversation_member.user_id, conversation_member.member_role, conversation_member.member_status, " +
      "account.handle, account.display_name FROM conversation_members conversation_member " +
      "JOIN user_accounts account ON account.id = conversation_member.user_id " +
      "WHERE conversation_member.conversation_id = $1 AND conversation_member.member_status = 'ACTIVE' " +
      "ORDER BY conversation_member.created_at ASC, conversation_member.user_id ASC",
      [conversation.id],
    );
    const keyState = await client.query<{
      expected_members: string; members_with_devices: string; expected: string; acknowledged: string;
    }>(
      "SELECT count(DISTINCT m.user_id)::text AS expected_members, " +
      "count(DISTINCT d.user_id)::text AS members_with_devices, " +
      "count(DISTINCT d.id)::text AS expected, count(DISTINCT a.device_id)::text AS acknowledged " +
      "FROM conversation_key_epochs e " +
      "JOIN conversation_members m ON m.conversation_id = e.conversation_id AND m.member_status = 'ACTIVE' " +
      "LEFT JOIN devices d ON d.user_id = m.user_id AND d.device_status = 'ACTIVE' " +
      "LEFT JOIN conversation_key_acks a ON a.conversation_id = e.conversation_id " +
      "AND a.membership_version = e.membership_version AND a.device_id = d.id " +
      "WHERE e.conversation_id = $1 AND e.membership_version = $2 " +
      "GROUP BY e.conversation_id, e.membership_version",
      [conversation.id, Number(conversation.membership_version)],
    );
    const expectedMembers = Number(keyState.rows[0]?.expected_members || 0);
    const membersWithDevices = Number(keyState.rows[0]?.members_with_devices || 0);
    const expected = Number(keyState.rows[0]?.expected || 0);
    const acknowledged = Number(keyState.rows[0]?.acknowledged || 0);
    return {
      id: conversation.id,
      type: conversation.conversation_type,
      title: conversation.title,
      ownerUserId: conversation.owner_user_id,
      membershipVersion: Number(conversation.membership_version),
      status: conversation.conversation_status,
      keyReady: expectedMembers > 0 && membersWithDevices === expectedMembers &&
        expected > 0 && expected === acknowledged,
      keySetupRequired: keyState.rowCount === 0,
      members: result.rows.map((member) => ({
        userId: member.user_id,
        role: member.member_role,
        status: member.member_status,
        handle: member.handle,
        displayName: member.display_name,
      })),
    };
  }
}

@Controller("v1/conversations")
@UseGuards(AuthGuard)
export class ConversationController {
  constructor(private readonly conversations: ConversationService) {}

  @Post()
  @HttpCode(HttpStatus.CREATED)
  create(@Req() request: Request, @Body() body: CreateConversationDto): Promise<Record<string, unknown>> {
    return this.conversations.create(requestActor(request), body);
  }

  @Get()
  list(@Req() request: Request): Promise<Array<Record<string, unknown>>> {
    return this.conversations.list(requestActor(request));
  }

  @Post(":conversationId/members/:userId")
  @HttpCode(HttpStatus.OK)
  addMember(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<Record<string, unknown>> {
    return this.conversations.addMember(requestActor(request), conversationId.toLowerCase(), userId);
  }

  @Delete(":conversationId/members/:userId")
  @HttpCode(HttpStatus.OK)
  removeMember(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<Record<string, unknown>> {
    return this.conversations.removeMember(requestActor(request), conversationId.toLowerCase(), userId);
  }

  @Delete(":conversationId")
  @HttpCode(HttpStatus.NO_CONTENT)
  close(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
  ): Promise<void> {
    return this.conversations.close(requestActor(request), conversationId.toLowerCase());
  }

  @Get(":conversationId/recipient-devices")
  recipientDevices(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
  ): Promise<Array<Record<string, unknown>>> {
    return this.conversations.recipientDevices(requestActor(request), conversationId.toLowerCase());
  }

  @Post(":conversationId/key-epochs")
  @HttpCode(HttpStatus.CREATED)
  createKeyEpoch(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: CreateConversationKeyEpochDto,
  ): Promise<Record<string, unknown>> {
    return this.conversations.createKeyEpoch(requestActor(request), conversationId.toLowerCase(), body);
  }

  @Get(":conversationId/key-epochs/:membershipVersion/envelope")
  keyEnvelope(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("membershipVersion") membershipVersionValue: string,
  ): Promise<Record<string, unknown>> {
    if (!/^[1-9][0-9]*$/.test(membershipVersionValue) || !Number.isSafeInteger(Number(membershipVersionValue))) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    return this.conversations.keyEnvelope(requestActor(request), conversationId.toLowerCase(), Number(membershipVersionValue));
  }

  @Post(":conversationId/key-epochs/:membershipVersion/ack")
  @HttpCode(HttpStatus.NO_CONTENT)
  acknowledgeKeyEpoch(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("membershipVersion") membershipVersionValue: string,
  ): Promise<void> {
    if (!/^[1-9][0-9]*$/.test(membershipVersionValue) || !Number.isSafeInteger(Number(membershipVersionValue))) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    return this.conversations.acknowledgeKeyEpoch(
      requestActor(request), conversationId.toLowerCase(), Number(membershipVersionValue),
    );
  }

  @Post(":conversationId/messages")
  @HttpCode(HttpStatus.CREATED)
  sendMessage(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: SendMessageDto,
  ): Promise<Record<string, unknown>> {
    return this.conversations.send(requestActor(request), conversationId.toLowerCase(), body);
  }

  @Get(":conversationId/messages")
  messages(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Query("after") after: string | undefined,
    @Query("latest") latest: string | undefined,
    @Query("before") before: string | undefined,
    @Query("limit") limit: string | undefined,
  ): Promise<Array<Record<string, unknown>>> {
    if (after !== undefined && (!/^\d+$/.test(after) || !Number.isSafeInteger(Number(after)))) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    if (before !== undefined && (!/^\d+$/.test(before) || !Number.isSafeInteger(Number(before)))) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    if (latest !== undefined && latest !== "true") {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    const hasLatestPage = latest === "true";
    const hasBeforePage = before !== undefined;
    if ((after !== undefined && (hasLatestPage || hasBeforePage || limit !== undefined)) ||
        (hasLatestPage && hasBeforePage) ||
        (limit !== undefined && !hasLatestPage && !hasBeforePage)) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    let pageLimit = 100;
    if (limit !== undefined) {
      if (!/^\d+$/.test(limit) || !Number.isSafeInteger(Number(limit)) || Number(limit) < 1 || Number(limit) > 100) {
        throw badRequest("VALIDATION_FAILED", "The request is invalid.");
      }
      pageLimit = Number(limit);
    }
    if (hasLatestPage) {
      return this.conversations.latestMessages(
        requestActor(request),
        conversationId.toLowerCase(),
        pageLimit,
      );
    }
    if (hasBeforePage) {
      return this.conversations.messagesBefore(
        requestActor(request),
        conversationId.toLowerCase(),
        Number(before),
        pageLimit,
      );
    }
    return this.conversations.messagesAfter(
      requestActor(request),
      conversationId.toLowerCase(),
      after === undefined ? 0 : Number(after),
    );
  }
}
