import {
  ArrayMaxSize,
  ArrayMinSize,
  IsArray,
  IsBoolean,
  IsEnum,
  IsIn,
  IsInt,
  IsNotEmpty,
  IsOptional,
  IsString,
  IsUUID,
  Max,
  MaxLength,
  Min,
  ValidateIf,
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
  Put,
  Query,
  Req,
  UseGuards,
} from "@nestjs/common";
import { Request } from "express";
import { createHash, randomBytes, randomUUID } from "node:crypto";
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
} from "./common";
import { AuthGuard } from "./auth.service";
import { RealtimeService } from "./realtime";
import { PushNotificationService } from "./push-notifications";
import {
  AppendAttachmentNoncesDto, appendAttachmentNonces, directAccountBundles, encode,
  GROUP_ENVELOPE_FIELDS, groupEnvelopeFields, lockActiveChatDevice, lockWritableChat,
  publicDeviceBundle, requireAttachmentNonceReservation, requireChatFields, requireChatNonce, requireGroupKeyCoverage,
  requireReactionMessage, ReserveChatNoncesDto, reserveChatNonces,
} from "./chat-keys";

enum ConversationType {
  DIRECT = "DIRECT",
  GROUP = "GROUP",
}

// Groups include their creator. Each account currently has at most one active device.
export const MAX_GROUP_MEMBERS = 100;
export const MAX_GROUP_INVITEES = MAX_GROUP_MEMBERS - 1;

const GROUP_AVATAR_IDS = [
  "monstera_leaf", "mountain_sunrise", "shiba_inu", "blue_whale", "rocket",
  "koi_fish", "crescent_moon", "fox", "cherry_blossom", "camping_tent",
] as const;
const DEFAULT_GROUP_AVATAR_ID = GROUP_AVATAR_IDS[0];

enum PacketKind {
  TEXT = "TEXT",
  ATTACHMENT = "ATTACHMENT",
}

export class CreateConversationDto {
  @IsEnum(ConversationType)
  type!: ConversationType;

  @IsOptional()
  @IsString()
  @MaxLength(120)
  title?: string;

  @IsOptional()
  @IsString()
  @IsIn([...GROUP_AVATAR_IDS])
  groupAvatarId?: string;

  @IsArray()
  @ArrayMinSize(1)
  @ArrayMaxSize(MAX_GROUP_INVITEES)
  @IsUUID(undefined, { each: true })
  memberUserIds!: string[];
}

export class UpdateConversationSettingsDto {
  @ValidateIf((_object, value) => value !== undefined)
  @IsBoolean()
  notificationsMuted?: boolean;

  @ValidateIf((_object, value) => value !== undefined)
  @IsInt()
  @Min(0)
  @Max(Number.MAX_SAFE_INTEGER)
  clearThroughSequence?: number;

  @ValidateIf((_object, value) => value !== undefined)
  @IsInt()
  @Min(0)
  @Max(Number.MAX_SAFE_INTEGER)
  readThroughSequence?: number;
}

export class RecipientEnvelopeDto {
  @IsUUID()
  recipientDeviceId!: string;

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

  @IsUUID("4")
  keyId!: string;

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
  @ArrayMaxSize(1)
  @IsUUID(undefined, { each: true })
  attachmentIds?: string[];

  @IsOptional() @IsString() @MaxLength(16)
  contextNonce?: string;

  @IsOptional() @IsString() @MaxLength(10923)
  contextCiphertext?: string;
}

export class MessageReactionDto {
  @IsUUID("4") clientMessageId!: string;
  @IsUUID("4") keyId!: string;
  @IsString() @MaxLength(16) nonce!: string;
  @IsString() @MaxLength(23) ciphertext!: string;
}

export class ListMessageReactionsDto {
  @IsArray() @ArrayMinSize(1) @ArrayMaxSize(40)
  @IsUUID("4", { each: true })
  messageIds!: string[];
}

export class ListMessageReactionEventsDto extends ListMessageReactionsDto {
  @IsOptional() @IsInt() @Min(0) @Max(Number.MAX_SAFE_INTEGER)
  after?: number;
}

const REACTION_PACKET_COLUMNS = "message_id,user_id,sender_device_id,client_message_id,key_id,nonce,ciphertext,revision";
const REACTION_READER_SCOPE =
  "JOIN encrypted_messages m ON m.id=r.message_id " +
  "JOIN conversation_members reader ON reader.conversation_id=m.conversation_id " +
  "AND reader.user_id=$3 AND reader.member_status='ACTIVE' " +
  "WHERE m.conversation_id=$1 AND m.recalled_at IS NULL AND m.id=ANY($2::uuid[])";
const REACTION_EVENT_PAGE_SIZE = 200;

export class CreateGroupKeyDto {
  @IsUUID("4")
  keyId!: string;

  @IsArray()
  @ArrayMinSize(1)
  @ArrayMaxSize(MAX_GROUP_MEMBERS)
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
  sequence_number?: string | number;
  [key: string]: unknown;
}

interface QueryExecutor {
  query<T extends QueryResultRow = QueryResultRow>(
    text: string,
    values?: unknown[],
  ): Promise<QueryResult<T>>;
}

const READER_MEMBERSHIP_JOIN =
  "JOIN conversation_members reader ON reader.conversation_id = message.conversation_id " +
  "AND reader.user_id = $1 AND reader.member_status = 'ACTIVE' " +
  "AND message.sequence_number > COALESCE(reader.cleared_through_sequence, 0) ";

@Injectable()
export class ConversationService {
  constructor(
    private readonly db: DatabaseService,
    private readonly realtime: RealtimeService,
    private readonly pushNotifications: PushNotificationService,
  ) {}

  async create(actor: AuthenticatedActor, request: CreateConversationDto): Promise<Record<string, unknown>> {
    const requested = request.memberUserIds.map((id) => id.toLowerCase());
    if (new Set(requested).size !== requested.length || requested.includes(actor.userId)) {
      throw badRequest("INVALID_CONVERSATION_MEMBERS", "Members must be unique and must not include the owner.");
    }
    if (request.type === ConversationType.GROUP && requested.length > MAX_GROUP_INVITEES) {
      throw badRequest("GROUP_MEMBER_LIMIT_EXCEEDED", `Nhóm chỉ cho phép tối đa ${MAX_GROUP_MEMBERS} thành viên`);
    }
    return this.db.tx(async (client) => {
      await this.lockUserAccounts(client, [actor.userId, ...requested]);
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
          "SELECT c.*, m.notifications_muted, m.cleared_through_sequence, m.settings_version, m.read_through_sequence " +
          "FROM conversations c JOIN conversation_members m ON m.conversation_id = c.id AND m.user_id = $3 " +
          "WHERE c.direct_user_low_id = $1 AND c.direct_user_high_id = $2",
          [low, high, actor.userId],
        );
        if (existing.rows[0]) return this.response(client, existing.rows[0]);
        const id = randomUUID();
        await client.query(
          "INSERT INTO conversations (id, conversation_type, owner_user_id, direct_user_low_id, direct_user_high_id) " +
          "VALUES ($1, 'DIRECT', $2, $3, $4)",
          [id, actor.userId, low, high],
        );
        await this.insertMember(client, id, actor.userId, "OWNER");
        await this.insertMember(client, id, requested[0], "MEMBER");
        const result = await client.query<Row>("SELECT * FROM conversations WHERE id = $1", [id]);
        return this.response(client, result.rows[0]);
      }
      if (request.type !== ConversationType.GROUP || requested.length === 0) {
        throw badRequest("INVALID_GROUP_MEMBERS", "A group requires at least one other member.");
      }
      const title = (request.title || "").trim();
      if (!title) throw badRequest("GROUP_TITLE_REQUIRED", "A group name is required.");
      const groupAvatarId = request.groupAvatarId || DEFAULT_GROUP_AVATAR_ID;
      const id = randomUUID();
      await client.query(
        "INSERT INTO conversations (id, conversation_type, title, owner_user_id, group_avatar_id) " +
        "VALUES ($1, 'GROUP', $2, $3, $4)",
        [id, title, actor.userId, groupAvatarId],
      );
      await this.insertMember(client, id, actor.userId, "OWNER");
      for (const userId of requested) await this.insertMember(client, id, userId, "MEMBER");
      const result = await client.query<Row>("SELECT * FROM conversations WHERE id = $1", [id]);
      return this.response(client, result.rows[0]);
    });
  }

  async list(actor: AuthenticatedActor, includeCalls = false): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT c.*, m.notifications_muted, m.cleared_through_sequence, m.settings_version, m.read_through_sequence, " +
      "(SELECT COUNT(*) FROM encrypted_messages message JOIN devices sender ON sender.id = message.sender_device_id " +
      " WHERE message.conversation_id = c.id AND sender.user_id <> m.user_id " +
      " AND message.sequence_number > GREATEST(m.read_through_sequence, m.cleared_through_sequence) " +
      " AND message.recalled_at IS NULL AND message.packet_kind IN ('TEXT', 'ATTACHMENT')) AS unread_count " +
      "FROM conversations c JOIN conversation_members m ON m.conversation_id = c.id " +
      "WHERE m.user_id = $1 AND m.member_status = 'ACTIVE' " +
      "AND (c.conversation_status = 'ACTIVE' OR " +
      "(c.conversation_type = 'GROUP' AND c.conversation_status = 'CLOSED')) " +
      "ORDER BY c.updated_at DESC",
      [actor.userId],
    );
    if (result.rows.length === 0) return [];
    const conversations = await Promise.all(result.rows.map((conversation) => this.response(this.db, conversation)));
    const visibleConversations = conversations.filter((conversation) =>
      conversation.type !== ConversationType.GROUP || conversation.status === "CLOSED" ||
      String(conversation.ownerUserId).toLowerCase() === actor.userId.toLowerCase() ||
      conversation.keyId != null);
    const latestMessages = await this.latestMessagePreviews(
      actor, visibleConversations.map((conversation) => String(conversation.id)), includeCalls,
    );
    for (const conversation of visibleConversations) {
      conversation.latestMessage = latestMessages.get(String(conversation.id)) ?? null;
    }
    return visibleConversations;
  }

  private async latestMessagePreviews(
    actor: AuthenticatedActor,
    conversationIds: string[],
    includeCalls: boolean,
  ): Promise<Map<string, Record<string, unknown>>> {
    const source = includeCalls ? "conversation_timeline_entries" : "encrypted_messages";
    const latest = await this.db.query<Row>(
      "SELECT DISTINCT ON (message.conversation_id) message.*, sender.user_id AS sender_user_id " +
      "FROM " + source + " message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      READER_MEMBERSHIP_JOIN +
      "WHERE message.conversation_id = ANY($2::uuid[]) " +
      "ORDER BY message.conversation_id, message.sequence_number DESC",
      [actor.userId, conversationIds],
    );
    if (latest.rows.length === 0) return new Map();

    const packets = await this.serializeMessages(latest.rows);
    return new Map(latest.rows.map((row, index) => [String(row.conversation_id), packets[index]]));
  }

  async updateSettings(actor: AuthenticatedActor, conversationId: string, request: UpdateConversationSettingsDto) {
    const changesNotificationOrHistory = request.notificationsMuted !== undefined || request.clearThroughSequence !== undefined;
    if (!changesNotificationOrHistory && request.readThroughSequence === undefined) {
      throw badRequest("VALIDATION_FAILED", "Provide a conversation setting.");
    }
    const settings = await this.db.tx(async (client) => {
      // Sending and clearing use the same conversation lock to order changes with new messages.
      const conversation = await this.lockConversation(client, conversationId);
      const through = request.clearThroughSequence === undefined ? null
        : Math.min(request.clearThroughSequence, Number(conversation.next_sequence) - 1);
      const readThrough = request.readThroughSequence === undefined ? null
        : Math.min(request.readThroughSequence, Number(conversation.next_sequence) - 1);
      const { rows: [member] } = await client.query<Row>(
        "UPDATE conversation_members SET notifications_muted = COALESCE($3, notifications_muted), " +
        "cleared_through_sequence = GREATEST(cleared_through_sequence, $4::bigint), " +
        "read_through_sequence = GREATEST(read_through_sequence, $5::bigint), " +
        "settings_version = settings_version + 1 " +
        "WHERE conversation_id = $1 AND user_id = $2 AND member_status = 'ACTIVE' " +
        "RETURNING notifications_muted, cleared_through_sequence, settings_version, read_through_sequence",
        [conversationId, actor.userId, request.notificationsMuted ?? null, through, readThrough],
      );
      if (!member) throw forbidden("CONVERSATION_ACCESS_DENIED");
      if (request.notificationsMuted === true || through !== null) {
        const allPending = request.notificationsMuted === true;
        await client.query(
          "UPDATE push_notification_outbox p SET delivery_status = 'DEVICE_PROCESSED', " +
          "processed_at = COALESCE(p.processed_at, now()), lease_token = NULL, leased_until = NULL " +
          "FROM encrypted_messages m WHERE m.id = p.message_id AND m.conversation_id = $1 AND p.user_id = $2 " +
          "AND p.delivery_status <> 'DEVICE_PROCESSED' AND ($3::boolean OR m.sequence_number <= $4)",
          [conversationId, actor.userId, allPending, through],
        );
      }
      return this.settingsResponse(member);
    });
    if (changesNotificationOrHistory) this.realtime.publishConversationSettingsChanged(conversationId, actor.userId);
    return settings;
  }

  async leaveGroup(actor: AuthenticatedActor, conversationId: string): Promise<void> {
    const recipients = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const conversation = await this.lockConversation(client, conversationId);
      if (conversation.conversation_type !== ConversationType.GROUP || conversation.conversation_status !== "ACTIVE") {
        throw conflict("GROUP_UNAVAILABLE", "Nhóm không còn hoạt động.");
      }
      if (String(conversation.owner_user_id).toLowerCase() === actor.userId.toLowerCase()) {
        throw forbidden("GROUP_OWNER_CANNOT_LEAVE");
      }
      const membership = await client.query<Row>(
        "SELECT member_status FROM conversation_members WHERE conversation_id=$1 AND user_id=$2 FOR UPDATE",
        [conversationId, actor.userId],
      );
      if (!membership.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
      if (membership.rows[0].member_status === "LEFT") return null;
      if (membership.rows[0].member_status !== "ACTIVE") throw forbidden("CONVERSATION_ACCESS_DENIED");

      await client.query(
        "UPDATE conversation_members SET member_status='LEFT',updated_at=now() WHERE conversation_id=$1 AND user_id=$2",
        [conversationId, actor.userId],
      );
      const revoked = [conversation.active_key_id, actor.userId];
      // A former member may have wrapped keys for other devices. Revoke grants addressed to them.
      await client.query(
        "DELETE FROM conversation_key_acks ack USING devices d WHERE ack.device_id=d.id AND ack.key_id=$1 AND d.user_id=$2", revoked,
      );
      await client.query(
        "DELETE FROM conversation_key_envelopes k USING devices d WHERE k.recipient_device_id=d.id AND k.key_id=$1 AND d.user_id=$2", revoked,
      );
      await client.query(
        "UPDATE chat_nonces n SET expires_at=now() FROM devices d " +
        "WHERE n.device_id=d.id AND n.key_id=$1 AND d.user_id=$2 AND n.expires_at>now()", revoked,
      );
      await client.query(
        "UPDATE attachments a SET attachment_status='ABORTED' FROM devices d " +
        "WHERE a.uploader_device_id=d.id AND a.key_id=$1 AND d.user_id=$2 AND a.attachment_status='PENDING'", revoked,
      );
      await client.query(
        "DELETE FROM group_member_additions WHERE conversation_id=$1 AND actor_user_id=$2 AND status='PREPARING'",
        [conversationId, actor.userId],
      );
      await client.query(
        "DELETE FROM push_notification_outbox p USING encrypted_messages m " +
        "WHERE p.message_id=m.id AND m.conversation_id=$1 AND p.user_id=$2 AND p.delivery_status<>'DEVICE_PROCESSED'",
        [conversationId, actor.userId],
      );
      await client.query("UPDATE conversations SET updated_at=now() WHERE id=$1", [conversationId]);
      const remaining = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'",
        [conversationId],
      );
      return [actor.userId, ...remaining.rows.map((row) => row.user_id)];
    });
    if (recipients) this.realtime.publishGroupMembersChanged(conversationId, recipients);
  }

  async close(actor: AuthenticatedActor, conversationId: string): Promise<void> {
    const recipients = await this.db.tx(async (client) => {
      const conversation = await this.lockConversation(client, conversationId);
      await this.requireGroupOwner(client, conversation, actor.userId);
      if (conversation.conversation_status === "CLOSED") return null;
      await client.query(
        "UPDATE conversations SET conversation_status = 'CLOSED', updated_at = now() WHERE id = $1",
        [conversationId],
      );
      const members = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id = $1 AND member_status = 'ACTIVE'",
        [conversationId],
      );
      return members.rows.map((member) => member.user_id);
    });
    if (recipients) this.realtime.publishGroupMembersChanged(conversationId, recipients);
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

  async writableKeyState(actor: AuthenticatedActor, conversationId: string): Promise<Record<string, unknown>> {
    await this.activeMember(this.db, conversationId, actor.userId);
    const { rows: [chat] } = await this.db.query<Row>(
      "SELECT active_key_id,conversation_type FROM conversations WHERE id=$1", [conversationId],
    );
    if (!chat) throw notFound("CONVERSATION_NOT_FOUND");
    return { keyId: chat.active_key_id, type: chat.conversation_type };
  }

  async ensureDirectKey(actor: AuthenticatedActor, conversationId: string): Promise<Record<string, unknown>> {
    return this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const chat = await lockWritableChat(client, actor, conversationId);
      if (chat.conversation_type !== "DIRECT") throw badRequest("DIRECT_CHAT_REQUIRED", "Cuộc trò chuyện không phải chat riêng.");
      const accounts = await directAccountBundles(client, conversationId);
      let keyId = chat.active_key_id;
      let salt: Buffer;
      let storedAccounts = accounts;
      if (!keyId) {
        keyId = randomUUID();
        salt = randomBytes(32);
        await client.query(
          "INSERT INTO conversation_keys(key_id,conversation_id,conversation_type,created_by_device_id,direct_salt,direct_accounts) " +
          "VALUES ($1,$2,'DIRECT',$3,$4,$5::jsonb)",
          [keyId, conversationId, actor.deviceId, salt, JSON.stringify(accounts)],
        );
        await client.query("UPDATE conversations SET active_key_id=$2 WHERE id=$1", [conversationId, keyId]);
      } else {
        const { rows: [key] } = await client.query<{ direct_salt: Buffer; direct_accounts: Record<string, unknown>[] }>(
          "SELECT direct_salt,direct_accounts FROM conversation_keys WHERE key_id=$1", [keyId],
        );
        salt = key.direct_salt;
        storedAccounts = key.direct_accounts;
      }
      return { conversationId, keyId, type: "DIRECT",
        publicSalt: encode(salt), accounts: storedAccounts };
    });
  }

  async createGroupKey(actor: AuthenticatedActor, conversationId: string,
      request: CreateGroupKeyDto): Promise<Record<string, unknown>> {
    const keyId = request.keyId.toLowerCase();
    const outcome = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const chat = await lockWritableChat(client, actor, conversationId);
      if (chat.conversation_type !== "GROUP") throw badRequest("GROUP_ACTION_REQUIRES_GROUP", "Group required.");
      if (chat.owner_user_id !== actor.userId) throw forbidden("GROUP_OWNER_REQUIRED");
      if (chat.active_key_id) {
        if (chat.active_key_id === keyId) return null;
        throw conflict("CONVERSATION_KEY_ALREADY_SET", "Khóa nhóm đã sẵn sàng.");
      }
      const members = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'",
        [conversationId],
      );
      const devices = await client.query<{ id: string; user_id: string }>(
        "SELECT id,user_id FROM devices WHERE user_id=ANY($1::uuid[]) AND device_status='ACTIVE' ORDER BY id FOR SHARE",
        [members.rows.map((member) => member.user_id)],
      );
      if (new Set(devices.rows.map((row) => row.user_id)).size !== members.rows.length) {
        throw conflict("RECIPIENT_DEVICE_UNAVAILABLE", "A group member has no active encryption device.");
      }
      this.validateEnvelopeRecipients(request.recipientEnvelopes, new Set(devices.rows.map((row) => row.id)));
      await client.query(
        "INSERT INTO conversation_keys(key_id,conversation_id,conversation_type,created_by_device_id) VALUES($1,$2,'GROUP',$3)",
        [keyId, conversationId, actor.deviceId],
      );
      for (const envelope of request.recipientEnvelopes) {
        await client.query(
          "INSERT INTO conversation_key_envelopes(key_id,recipient_device_id,sender_device_id,hkdf_salt,nonce,encrypted_conversation_key) " +
          "VALUES($1,$2,$3,$4,$5,$6)",
          [keyId, envelope.recipientDeviceId.toLowerCase(), actor.deviceId, ...groupEnvelopeFields(envelope)],
        );
      }
      await client.query("UPDATE conversations SET active_key_id=$2 WHERE id=$1", [conversationId, keyId]);
      return devices.rows.map((row) => row.user_id);
    });
    if (outcome) this.realtime.publishGroupMembersChanged(conversationId, outcome);
    return { conversationId, keyId };
  }

  async keyContext(actor: AuthenticatedActor, conversationId: string, keyId: string): Promise<Record<string, unknown>> {
    await this.activeMember(this.db, conversationId, actor.userId);
    const { rows: [row] } = await this.db.query<Row>(
      "SELECT e.*,c.conversation_type,k.recipient_device_id,k.hkdf_salt,k.nonce,k.encrypted_conversation_key," +
      "d.id AS device_id,d.user_id,d.key_version,d.fingerprint,d.agreement_public_key,d.signing_public_key,d.public_key_signature " +
      "FROM conversation_keys e JOIN conversations c ON c.id=e.conversation_id " +
      "JOIN conversation_members m ON m.conversation_id=e.conversation_id AND m.user_id=$3 AND m.member_status='ACTIVE' " +
      "LEFT JOIN conversation_key_envelopes k ON k.key_id=e.key_id AND k.recipient_device_id=$4 " +
      "LEFT JOIN devices d ON d.id=k.sender_device_id WHERE e.conversation_id=$1 AND e.key_id=$2",
      [conversationId, keyId, actor.userId, actor.deviceId],
    );
    if (!row) throw notFound("CONVERSATION_KEY_ENVELOPE_NOT_FOUND");
    const context = { conversationId, keyId, type: row.conversation_type };
    if (row.conversation_type === "DIRECT") {
      if (actor.switchRequestId) throw forbidden("CONVERSATION_ACCESS_DENIED");
      return { ...context, publicSalt: encode(row.direct_salt), accounts: row.direct_accounts };
    }
    if (!row.recipient_device_id) throw notFound("CONVERSATION_KEY_ENVELOPE_NOT_FOUND");
    return { ...context, senderDevice: publicDeviceBundle(row), recipientEnvelope: {
      recipientDeviceId: row.recipient_device_id, hkdfSalt: encode(row.hkdf_salt),
      nonce: encode(row.nonce), encryptedContentKey: encode(row.encrypted_conversation_key),
    } };
  }

  async acknowledgeGroupKey(actor: AuthenticatedActor, conversationId: string, keyId: string): Promise<void> {
    await this.activeMember(this.db, conversationId, actor.userId);
    const result = await this.db.query(
      "INSERT INTO conversation_key_acks(key_id,device_id) SELECT e.key_id,k.recipient_device_id " +
      "FROM conversation_keys e JOIN conversation_key_envelopes k USING(key_id) " +
      "JOIN conversation_members m ON m.conversation_id=e.conversation_id AND m.user_id=$4 AND m.member_status='ACTIVE' " +
      "WHERE e.conversation_id=$1 AND e.key_id=$2 AND k.recipient_device_id=$3 " +
      "ON CONFLICT(key_id,device_id) DO UPDATE SET acknowledged_at=now()",
      [conversationId, keyId, actor.deviceId, actor.userId],
    );
    if (!result.rowCount) throw notFound("CONVERSATION_KEY_ENVELOPE_NOT_FOUND");
  }

  async reserveNonces(actor: AuthenticatedActor, conversationId: string, request: ReserveChatNoncesDto) {
    const reservation = await this.db.tx((client) => reserveChatNonces(client, actor, conversationId, request));
    if (!reservation) throw conflict("CHAT_KEY_CHANGED", "Khóa cuộc trò chuyện đã thay đổi. Hãy thử lại.");
    return reservation;
  }

  async appendAttachmentNonces(actor: AuthenticatedActor, conversationId: string, body: AppendAttachmentNoncesDto) {
    const appended = await this.db.tx(client => appendAttachmentNonces(client, actor, conversationId, body));
    if (!appended) throw conflict("CHAT_KEY_CHANGED", "Khóa cuộc trò chuyện đã thay đổi. Hãy gửi lại tệp.");
  }

  async send(
    actor: AuthenticatedActor,
    conversationId: string,
    request: SendMessageDto,
  ): Promise<Record<string, unknown>> {
    const keyId = request.keyId.toLowerCase();
    const clientMessageId = request.clientMessageId.toLowerCase();
    const attachmentIds = (request.attachmentIds ?? []).map((id) => id.toLowerCase());
    if (attachmentIds.length !== (request.packetKind === PacketKind.ATTACHMENT ? 1 : 0)) {
      throw badRequest("ATTACHMENT_PACKET_KIND_REQUIRED", "Invalid packet attachments.");
    }
    const nonce = decodeExact(request.nonce, 12, "nonce");
    const ciphertext = decodeBase64Url(request.ciphertext, 262144, "ciphertext");
    if (ciphertext.length <= 16) throw badRequest("CHAT_CIPHERTEXT_INVALID", "Invalid encrypted packet.");
    const contextNonce = request.contextNonce == null ? null : decodeExact(request.contextNonce, 12, "contextNonce");
    const contextCiphertext = request.contextCiphertext == null ? null
      : decodeBase64Url(request.contextCiphertext, 8192, "contextCiphertext");
    if ((contextNonce === null) !== (contextCiphertext === null) ||
        (contextCiphertext !== null && contextCiphertext.length <= 16)) {
      throw badRequest("CHAT_CIPHERTEXT_INVALID", "Invalid encrypted message context.");
    }
    const outcome = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const conversation = await lockWritableChat(client, actor, conversationId);
      const existing = (await client.query<Row>(
        "SELECT * FROM encrypted_messages WHERE sender_device_id=$1 AND client_message_id=$2",
        [actor.deviceId, clientMessageId],
      )).rows[0];
      if (existing) {
        const linked = await client.query<{ attachment_id: string }>(
          "SELECT attachment_id FROM message_attachments WHERE message_id=$1", [existing.id],
        );
        const sameContext = contextNonce && contextCiphertext
          ? (existing.context_nonce as Buffer | null)?.equals(contextNonce) &&
            (existing.context_ciphertext as Buffer | null)?.equals(contextCiphertext)
          : existing.context_nonce === null;
        const samePayload = existing.recalled_at
          ? (existing.recalled_packet_digest as Buffer).equals(this.packetDigest(ciphertext, contextNonce, contextCiphertext))
          : (existing.ciphertext as Buffer).equals(ciphertext) && sameContext;
        if (existing.conversation_id !== conversationId || existing.key_id !== keyId ||
            existing.packet_kind !== request.packetKind ||
            !(existing.nonce as Buffer).equals(nonce) || !samePayload ||
            linked.rows.length !== attachmentIds.length || linked.rows[0]?.attachment_id !== attachmentIds[0]) {
          throw conflict("CLIENT_MESSAGE_ID_REUSED", "This message ID already identifies another packet.");
        }
        return { response: this.messageResponse(existing, attachmentIds, actor.userId), event: undefined };
      }
      if (conversation.active_key_id !== keyId) {
        throw conflict("CHAT_KEY_CHANGED", "Khóa cuộc trò chuyện đã thay đổi. Hãy gửi lại nội dung.");
      }
      await requireGroupKeyCoverage(client, conversation);
      const attachmentId = attachmentIds[0] ?? null;
      let reservationId: string | null = null;
      let contextOrdinal = 1;
      if (attachmentId !== null) {
        const { rows: [attachment] } = await client.query<Row>(
          "SELECT reservation_id FROM attachments WHERE id=$1 AND conversation_id=$2 AND uploader_device_id=$3 " +
          "AND key_id=$4 AND client_message_id=$5 AND attachment_status='READY'",
          [attachmentId, conversationId, actor.deviceId, keyId, clientMessageId],
        );
        if (!attachment) throw badRequest("ATTACHMENT_NOT_SENDABLE", "The attachment does not match this packet.");
        reservationId = String(attachment.reservation_id);
        if (contextNonce) {
          const reservation = await requireAttachmentNonceReservation(
            client, actor, keyId, clientMessageId, attachmentId, reservationId,
          );
          if (reservation.contextOrdinal === null) {
            throw conflict("CHAT_NONCE_NOT_RESERVED", "Lượt gửi đã hết hạn. Hãy gửi lại nội dung.");
          }
          contextOrdinal = reservation.contextOrdinal;
        }
      }
      await requireChatNonce(client, actor, keyId, nonce, clientMessageId, attachmentId, 0, reservationId);
      if (contextNonce) {
        await requireChatNonce(client, actor, keyId, contextNonce, clientMessageId, attachmentId,
          contextOrdinal, reservationId);
      }
      const memberResult = await client.query<{ user_id: string; display_name: string }>(
        "SELECT m.user_id,u.display_name FROM conversation_members m JOIN user_accounts u ON u.id=m.user_id " +
        "WHERE m.conversation_id=$1 AND m.member_status='ACTIVE'", [conversationId],
      );
      const memberIds = memberResult.rows.map((row) => row.user_id);
      const senderName = memberResult.rows.find((row) => row.user_id === actor.userId)?.display_name || "Người dùng";
      const messageId = randomUUID();
      const sequence = Number(conversation.next_sequence);
      const now = new Date();
      await client.query("UPDATE conversations SET next_sequence=next_sequence+1,updated_at=$1 WHERE id=$2", [now, conversationId]);
      const { rows: [message] } = await client.query<Row>(
        "INSERT INTO encrypted_messages(id,conversation_id,sender_device_id,client_message_id," +
        "sequence_number,key_id,packet_kind,nonce,ciphertext,created_at,context_nonce,context_ciphertext) " +
        "VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12) RETURNING *",
        [messageId, conversationId, actor.deviceId, clientMessageId,
          sequence, keyId, request.packetKind, nonce, ciphertext, now, contextNonce, contextCiphertext],
      );
      for (const attachmentId of attachmentIds) {
        await client.query(
          "INSERT INTO message_attachments (message_id, attachment_id) VALUES ($1, $2)",
          [messageId, attachmentId],
        );
      }
      const recipients = memberIds.filter((id) => id !== actor.userId);
      const notificationTitle = conversation.conversation_type === ConversationType.GROUP
        ? String(conversation.title || "Nhóm chat")
        : senderName;
      const event = {
        messageId,
        conversationId,
        sequenceNumber: sequence,
        recipientUserIds: recipients,
        conversationType: String(conversation.conversation_type || ConversationType.DIRECT),
        conversationTitle: notificationTitle,
        groupAvatarId: conversation.group_avatar_id == null ? null : String(conversation.group_avatar_id),
        senderUserId: actor.userId,
        senderName,
        packetKind: request.packetKind,
      };
      await this.pushNotifications.enqueueNewMessage(client, event);
      return {
        response: this.messageResponse(message, attachmentIds, actor.userId),
        event,
      };
    });
    if (outcome.event) {
      this.realtime.publishMessage(
        outcome.event.messageId,
        outcome.event.conversationId,
        outcome.event.recipientUserIds,
      );
    }
    return outcome.response;
  }

  async recall(actor: AuthenticatedActor, conversationId: string, messageId: string) {
    const outcome = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const conversation = await lockWritableChat(client, actor, conversationId);
      const { rows: [existing] } = await client.query<Row>(
        "SELECT m.*,d.user_id AS sender_user_id FROM encrypted_messages m " +
        "JOIN devices d ON d.id=m.sender_device_id WHERE m.id=$1 AND m.conversation_id=$2",
        [messageId, conversationId],
      );
      if (!existing) throw notFound("MESSAGE_NOT_FOUND");
      if (existing.sender_user_id !== actor.userId) throw forbidden("MESSAGE_RECALL_SENDER_REQUIRED");
      if (existing.recalled_at) return { message: existing, users: [] };

      const digest = this.packetDigest(existing.ciphertext as Buffer,
        existing.context_nonce as Buffer | null, existing.context_ciphertext as Buffer | null);
      const { rows: [message] } = await client.query<Row>(
        "UPDATE encrypted_messages SET recalled_at=now(),recall_sequence=$2,recalled_packet_digest=$3," +
        "ciphertext=decode('','hex'),context_nonce=NULL,context_ciphertext=NULL WHERE id=$1 RETURNING *",
        [messageId, conversation.next_recall_sequence, digest],
      );
      await client.query("UPDATE conversations SET next_recall_sequence=next_recall_sequence+1 WHERE id=$1", [conversationId]);
      await client.query("DELETE FROM message_reactions WHERE message_id=$1", [messageId]);
      await client.query("DELETE FROM message_reaction_events WHERE message_id=$1", [messageId]);
      await client.query(
        "UPDATE push_notification_outbox SET delivery_status='DEVICE_PROCESSED',processed_at=COALESCE(processed_at,now())," +
        "lease_token=NULL,leased_until=NULL WHERE message_id=$1 AND delivery_status<>'DEVICE_PROCESSED'", [messageId],
      );
      const { rows: members } = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'", [conversationId],
      );
      return { message, users: members.map((member) => member.user_id) };
    });
    if (outcome.users.length) this.realtime.publishMessageRecall(conversationId, messageId, outcome.users);
    return this.recallResponse(outcome.message);
  }

  async recallsAfter(actor: AuthenticatedActor, conversationId: string, after: number) {
    await this.activeMember(this.db, conversationId, actor.userId);
    const { rows } = await this.db.query<Row>(
      "SELECT m.id,m.recalled_at,m.recall_sequence FROM encrypted_messages m " +
      "JOIN conversation_members viewer ON viewer.conversation_id=m.conversation_id " +
      "AND viewer.user_id=$3 AND viewer.member_status='ACTIVE' " +
      "WHERE m.conversation_id=$1 AND m.recall_sequence>$2 ORDER BY m.recall_sequence LIMIT 100",
      [conversationId, after, actor.userId],
    );
    return rows.map((row) => this.recallResponse(row));
  }

  private recallResponse(row: Row) {
    return { messageId: row.id, recalledAt: (row.recalled_at as Date).toISOString(), sequence: Number(row.recall_sequence) };
  }

  private packetDigest(ciphertext: Buffer, contextNonce: Buffer | null, contextCiphertext: Buffer | null): Buffer {
    const length = Buffer.alloc(4);
    length.writeUInt32BE(ciphertext.length);
    const hash = createHash("sha256").update(length).update(ciphertext);
    if (contextNonce && contextCiphertext) hash.update(contextNonce).update(contextCiphertext);
    return hash.digest();
  }

  async react(actor: AuthenticatedActor, conversationId: string, messageId: string,
      request: MessageReactionDto, append = false): Promise<Record<string, unknown>> {
    const keyId = request.keyId.toLowerCase();
    const clientMessageId = request.clientMessageId.toLowerCase();
    const nonce = decodeExact(request.nonce, 12, "nonce");
    const ciphertext = decodeExact(request.ciphertext, 17, "ciphertext");
    const outcome = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const chat = await lockWritableChat(client, actor, conversationId);
      await requireReactionMessage(client, conversationId, messageId);
      const { rows: [reservation] } = await client.query<{ reaction_consumed: boolean; fresh: boolean }>(
        "SELECT reaction_consumed,expires_at>now() AS fresh FROM chat_nonces " +
        "WHERE key_id=$1 AND nonce=$2 AND device_id=$3 AND client_message_id=$4 AND reaction_message_id=$5",
        [keyId, nonce, actor.deviceId, clientMessageId, messageId],
      );
      if (reservation?.reaction_consumed) {
        if (append) {
          const { rows: [accepted] } = await client.query<Row>(
            "SELECT * FROM message_reaction_events " +
            "WHERE message_id=$1 AND user_id=$2 AND client_message_id=$3 AND key_id=$4 AND nonce=$5",
            [messageId, actor.userId, clientMessageId, keyId, nonce],
          );
          if (!accepted || !ciphertext.equals(accepted.ciphertext as Buffer)) {
            throw conflict("CLIENT_MESSAGE_ID_REUSED", "Lượt thả này đã được xử lý.");
          }
          return { reaction: accepted, members: [] };
        }
        const latest = await this.latestReaction(client, messageId, actor.userId);
        if (!latest) throw conflict("CLIENT_MESSAGE_ID_REUSED", "Lượt thả này đã được xử lý.");
        return { reaction: latest, members: [] };
      }
      if (chat.active_key_id !== keyId) {
        throw conflict("CHAT_KEY_CHANGED", "Khóa cuộc trò chuyện đã thay đổi. Hãy thử lại.");
      }
      if (!reservation?.fresh) throw conflict("CHAT_NONCE_NOT_RESERVED", "Lượt gửi đã hết hạn. Hãy thử lại.");
      await requireGroupKeyCoverage(client, chat);
      // The conversation lock serializes the revision across both kinds of reaction writes.
      const latest = await this.latestReaction(client, messageId, actor.userId);
      const revision = (BigInt(String(latest?.revision ?? 0)) + 1n).toString();
      const { rows: [reaction] } = await client.query<Row>(
        append
          ? "INSERT INTO message_reaction_events(" + REACTION_PACKET_COLUMNS + ") VALUES($1,$2,$3,$4,$5,$6,$7,$8) " +
            "ON CONFLICT(message_id,user_id,client_message_id) DO NOTHING RETURNING *"
          : "INSERT INTO message_reactions(" + REACTION_PACKET_COLUMNS + ") VALUES($1,$2,$3,$4,$5,$6,$7,$8) " +
            "ON CONFLICT(message_id,user_id) DO UPDATE SET " +
            "sender_device_id=EXCLUDED.sender_device_id,client_message_id=EXCLUDED.client_message_id," +
            "key_id=EXCLUDED.key_id,nonce=EXCLUDED.nonce,ciphertext=EXCLUDED.ciphertext,revision=EXCLUDED.revision RETURNING *",
        [messageId, actor.userId, actor.deviceId, clientMessageId, keyId, nonce, ciphertext, revision],
      );
      if (!reaction) throw conflict("CLIENT_MESSAGE_ID_REUSED", "Lượt thả này đã được xử lý.");
      await client.query("UPDATE chat_nonces SET reaction_consumed=true WHERE key_id=$1 AND nonce=$2", [keyId, nonce]);
      const { rows: members } = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'",
        [conversationId],
      );
      return { reaction, members: members.map((member) => member.user_id) };
    });
    if (outcome.members.length) {
      this.realtime.publishMessageReaction(conversationId, messageId, outcome.members);
    }
    return this.reactionResponse(outcome.reaction, append);
  }

  private async latestReaction(client: QueryExecutor, messageId: string, userId: string) {
    const { rows: [latest] } = await client.query<Row>(
      "SELECT * FROM (SELECT " + REACTION_PACKET_COLUMNS + " FROM message_reactions WHERE message_id=$1 AND user_id=$2 " +
      "UNION ALL (SELECT " + REACTION_PACKET_COLUMNS + " FROM message_reaction_events WHERE message_id=$1 AND user_id=$2 " +
      "ORDER BY revision DESC LIMIT 1)) r ORDER BY revision DESC LIMIT 1",
      [messageId, userId],
    );
    return latest;
  }

  async reactions(actor: AuthenticatedActor, conversationId: string, messageIds: string[]) {
    await this.activeMember(this.db, conversationId, actor.userId);
    const { rows } = await this.db.query<Row>(
      "SELECT DISTINCT ON (r.message_id,r.user_id) r.* FROM (SELECT " + REACTION_PACKET_COLUMNS +
      " FROM message_reactions UNION ALL SELECT " + REACTION_PACKET_COLUMNS + " FROM message_reaction_events) r " +
      REACTION_READER_SCOPE + " ORDER BY r.message_id,r.user_id,r.revision DESC",
      [conversationId, messageIds, actor.userId],
    );
    return rows.map((row) => this.reactionResponse(row));
  }

  async reactionEvents(actor: AuthenticatedActor, conversationId: string, messageIds: string[], after: number) {
    await this.activeMember(this.db, conversationId, actor.userId);
    const scope = [conversationId, messageIds, actor.userId];
    const [legacy, events] = await Promise.all([
      after === 0 ? this.db.query<Row>("SELECT r.* FROM message_reactions r " + REACTION_READER_SCOPE, scope) : null,
      this.db.query<Row>(
        "SELECT r.* FROM message_reaction_events r " + REACTION_READER_SCOPE +
        " AND r.event_sequence>$4 ORDER BY r.event_sequence LIMIT $5",
        [...scope, after, REACTION_EVENT_PAGE_SIZE + 1],
      ),
    ]);
    const page = events.rows.slice(0, REACTION_EVENT_PAGE_SIZE);
    return {
      reactions: [
        ...(legacy?.rows ?? []).map((row) => this.reactionResponse(row)),
        ...page.map((row) => this.reactionResponse(row, true)),
      ],
      nextAfter: events.rows.length > page.length ? Number(page[page.length - 1].event_sequence) : null,
    };
  }

  private reactionResponse(row: Row, additive = false): Record<string, unknown> {
    return {
      messageId: row.message_id,
      userId: row.user_id,
      senderDeviceId: row.sender_device_id,
      clientMessageId: row.client_message_id,
      keyId: row.key_id,
      nonce: encode(row.nonce),
      ciphertext: encode(row.ciphertext),
      revision: Number(row.revision),
      ...(additive ? { additive: true } : {}),
    };
  }

  async messagesAfter(
    actor: AuthenticatedActor,
    conversationId: string,
    after: number,
    includeCalls = false,
  ): Promise<Array<Record<string, unknown>>> {
    await this.activeMember(this.db, conversationId, actor.userId);
    const source = includeCalls ? "conversation_timeline_entries" : "encrypted_messages";
    const messages = await this.db.query<Row>(
      "SELECT message.*, sender.user_id AS sender_user_id FROM " + source + " message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      READER_MEMBERSHIP_JOIN +
      "WHERE message.conversation_id = $2 AND message.sequence_number > $3 " +
      "ORDER BY message.sequence_number ASC LIMIT 100",
      [actor.userId, conversationId, after],
    );
    return this.serializeMessages(messages.rows);
  }

  async latestMessages(
    actor: AuthenticatedActor,
    conversationId: string,
    limit: number,
    includeCalls = false,
  ): Promise<Array<Record<string, unknown>>> {
    await this.activeMember(this.db, conversationId, actor.userId);
    const source = includeCalls ? "conversation_timeline_entries" : "encrypted_messages";
    const messages = await this.db.query<Row>(
      "SELECT message.*, sender.user_id AS sender_user_id FROM " + source + " message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      READER_MEMBERSHIP_JOIN +
      "WHERE message.conversation_id = $2 " +
      "ORDER BY message.sequence_number DESC LIMIT $3",
      [actor.userId, conversationId, limit],
    );
    return this.serializeMessages([...messages.rows].reverse());
  }

  async messagesBefore(
    actor: AuthenticatedActor,
    conversationId: string,
    before: number,
    limit: number,
    includeCalls = false,
  ): Promise<Array<Record<string, unknown>>> {
    await this.activeMember(this.db, conversationId, actor.userId);
    const source = includeCalls ? "conversation_timeline_entries" : "encrypted_messages";
    const messages = await this.db.query<Row>(
      "SELECT message.*, sender.user_id AS sender_user_id FROM " + source + " message " +
      "JOIN devices sender ON sender.id = message.sender_device_id " +
      READER_MEMBERSHIP_JOIN +
      "WHERE message.conversation_id = $2 AND message.sequence_number < $3 " +
      "ORDER BY message.sequence_number DESC LIMIT $4",
      [actor.userId, conversationId, before, limit],
    );
    return this.serializeMessages([...messages.rows].reverse());
  }

  private async serializeMessages(
    messages: Row[],
  ): Promise<Array<Record<string, unknown>>> {
    if (messages.length === 0) return [];
    const ids = messages.map((message) => message.id);
    const attachments = await this.db.query<{ message_id: string; attachment_id: string }>(
      "SELECT message_id, attachment_id FROM message_attachments WHERE message_id = ANY($1::uuid[])", [ids],
    );
    const attachmentsByMessage = new Map<string, string[]>();
    for (const item of attachments.rows) {
      const list = attachmentsByMessage.get(item.message_id) || [];
      list.push(item.attachment_id);
      attachmentsByMessage.set(item.message_id, list);
    }
    return messages.map((message) => this.messageResponse(
      message,
      attachmentsByMessage.get(String(message.id)) || [],
      String(message.sender_user_id),
    ));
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

  private messageResponse(
    message: Row,
    attachmentIds: string[],
    senderUserId: string,
  ): Record<string, unknown> {
    const createdAt = message.created_at instanceof Date ? message.created_at : new Date(String(message.created_at));
    if (message.packet_kind === "CALL_HISTORY") {
      const recipientBusy = message.outcome === "BUSY";
      return {
        id: message.id, senderDeviceId: message.sender_device_id, senderUserId,
        sequenceNumber: Number(message.sequence_number), packetKind: message.packet_kind, createdAt: createdAt.toISOString(),
        callHistory: {
          // Older clients only recognize the original outcome values.
          mediaKind: message.media_kind, outcome: recipientBusy ? "FAILED" : message.outcome,
          ...(recipientBusy ? { reason: "RECIPIENT_BUSY" } : {}),
          ...(message.duration_seconds === null ? {} : { durationSeconds: Number(message.duration_seconds) }),
        },
      };
    }
    return {
      id: message.id,
      clientMessageId: message.client_message_id,
      senderDeviceId: message.sender_device_id,
      senderUserId,

      sequenceNumber: Number(message.sequence_number),
      keyId: message.key_id,
      packetKind: message.packet_kind,
      nonce: Buffer.from(message.nonce as Buffer).toString("base64url"),
      ciphertext: Buffer.from(message.ciphertext as Buffer).toString("base64url"),
      ...(message.context_nonce && message.context_ciphertext ? {
        contextNonce: encode(message.context_nonce), contextCiphertext: encode(message.context_ciphertext),
      } : {}),
      createdAt: createdAt.toISOString(),
      ...(message.recalled_at ? { recalledAt: (message.recalled_at as Date).toISOString() } : {}),
      attachmentIds: message.recalled_at ? [] : attachmentIds,
    };
  }

  private async requireGroupOwner(client: QueryExecutor, conversation: Row, userId: string): Promise<void> {
    if (conversation.conversation_type !== "GROUP") {
      throw badRequest("GROUP_ACTION_REQUIRES_GROUP", "This action is only available for groups.");
    }
    if (String(conversation.owner_user_id) !== userId) throw forbidden("GROUP_OWNER_REQUIRED");
    const member = await client.query(
      "SELECT 1 FROM conversation_members WHERE conversation_id = $1 AND user_id = $2 " +
      "AND member_status = 'ACTIVE' AND member_role = 'OWNER'",
      [conversation.id, userId],
    );
    if (!member.rowCount) throw forbidden("GROUP_OWNER_REQUIRED");
  }

  private async activeMember(client: QueryExecutor, conversationId: string, userId: string): Promise<void> {
    const result = await client.query(
      "SELECT 1 FROM conversation_members " +
      "WHERE conversation_id = $1 AND user_id = $2 AND member_status = 'ACTIVE'",
      [conversationId, userId],
    );
    if (!result.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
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

  private async lockUserAccounts(client: QueryExecutor, userIds: string[]): Promise<void> {
    const orderedIds = [...new Set(userIds.map((userId) => userId.toLowerCase()))].sort();
    const result = await client.query<{ id: string }>(
      "SELECT id FROM user_accounts WHERE id = ANY($1::uuid[]) ORDER BY id FOR UPDATE",
      [orderedIds],
    );
    if (result.rowCount !== orderedIds.length) throw notFound("ACTIVE_USER_NOT_FOUND");
  }

  private async areAcceptedFriends(client: QueryExecutor, first: string, second: string): Promise<boolean> {
    const [low, high] = this.orderedPair(first, second);
    const result = await client.query(
      "SELECT 1 FROM friendships WHERE user_low_id = $1 AND user_high_id = $2 " +
      "AND friendship_status = 'ACCEPTED' FOR SHARE",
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
  ): Promise<void> {
    await client.query(
      "INSERT INTO conversation_members (conversation_id, user_id, member_role, member_status) " +
      "VALUES ($1, $2, $3, 'ACTIVE')",
      [conversationId, userId, role],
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
    const keyState = await this.keyState(client, conversation);
    return {
      id: conversation.id,
      type: conversation.conversation_type,
      title: conversation.title,
      groupAvatarId: conversation.group_avatar_id ?? null,
      ownerUserId: conversation.owner_user_id,

      status: conversation.conversation_status,
      keyId: conversation.active_key_id ?? null,
      keyReady: keyState.keyReady,
      keySetupRequired: keyState.keySetupRequired,
      unreadCount: Number(conversation.unread_count ?? 0),
      settings: this.settingsResponse(conversation),
      members: result.rows.map((member) => ({
        userId: member.user_id,
        role: member.member_role,
        status: member.member_status,
        handle: member.handle,
        displayName: member.display_name,
      })),
    };
  }

  private settingsResponse(row: Row) {
    return {
      notificationsMuted: row.notifications_muted === true,
      clearedThroughSequence: row.cleared_through_sequence == null ? null : Number(row.cleared_through_sequence),
      version: Number(row.settings_version ?? 0),
      readThroughSequence: Number(row.read_through_sequence ?? 0),
    };
  }

  private async keyState(client: QueryExecutor, conversation: Row): Promise<{
    keyReady: boolean;
    keySetupRequired: boolean;
  }> {
    if (conversation.conversation_type === "DIRECT" || !conversation.active_key_id) {
      return { keyReady: !!conversation.active_key_id, keySetupRequired: !conversation.active_key_id };
    }
    const uncovered = await client.query(
      "SELECT 1 FROM conversation_members m LEFT JOIN devices d ON d.user_id=m.user_id AND d.device_status='ACTIVE' " +
      "LEFT JOIN conversation_key_envelopes k ON k.key_id=$2 AND k.recipient_device_id=d.id " +
      "WHERE m.conversation_id=$1 AND m.member_status='ACTIVE' AND k.recipient_device_id IS NULL LIMIT 1",
      [conversation.id, conversation.active_key_id],
    );
    return { keyReady: !uncovered.rowCount, keySetupRequired: false };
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
  list(@Req() request: Request, @Query("includeCalls") includeCalls?: string): Promise<Array<Record<string, unknown>>> {
    return this.conversations.list(requestActor(request), includeCalls === "true");
  }

  @Put(":conversationId/settings")
  updateSettings(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: UpdateConversationSettingsDto,
  ) {
    return this.conversations.updateSettings(requestActor(request), conversationId.toLowerCase(), body);
  }

  @Delete(":conversationId")
  @HttpCode(HttpStatus.NO_CONTENT)
  close(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
  ): Promise<void> {
    return this.conversations.close(requestActor(request), conversationId.toLowerCase());
  }

  @Post(":conversationId/leave")
  @HttpCode(HttpStatus.NO_CONTENT)
  leaveGroup(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
  ): Promise<void> {
    return this.conversations.leaveGroup(requestActor(request), conversationId.toLowerCase());
  }

  @Get(":conversationId/recipient-devices")
  recipientDevices(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
  ): Promise<Array<Record<string, unknown>>> {
    return this.conversations.recipientDevices(requestActor(request), conversationId.toLowerCase());
  }

  @Post(":conversationId/group-key")
  @HttpCode(HttpStatus.CREATED)
  createGroupKey(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: CreateGroupKeyDto,
  ): Promise<Record<string, unknown>> {
    requireChatFields(request.body, ["keyId", "recipientEnvelopes"]);
    for (const envelope of request.body.recipientEnvelopes) requireChatFields(envelope, GROUP_ENVELOPE_FIELDS);
    return this.conversations.createGroupKey(requestActor(request), conversationId.toLowerCase(), body);
  }

  @Get(":conversationId/keys/current")
  writableKeyState(@Req() request: Request,
      @Param("conversationId", new ParseUUIDPipe({ version: "4" })) id: string) {
    return this.conversations.writableKeyState(requestActor(request), id.toLowerCase());
  }

  @Post(":conversationId/direct-key")
  @HttpCode(HttpStatus.OK)
  ensureDirectKey(@Req() request: Request,
      @Param("conversationId", new ParseUUIDPipe({ version: "4" })) id: string) {
    return this.conversations.ensureDirectKey(requestActor(request), id.toLowerCase());
  }

  @Get(":conversationId/keys/:keyId")
  keyContext(@Req() request: Request, @Param("conversationId", new ParseUUIDPipe({ version: "4" })) id: string,
      @Param("keyId", new ParseUUIDPipe({ version: "4" })) keyId: string) {
    return this.conversations.keyContext(requestActor(request), id.toLowerCase(), keyId.toLowerCase());
  }

  @Post(":conversationId/keys/:keyId/ack")
  @HttpCode(HttpStatus.NO_CONTENT)
  acknowledgeGroupKey(@Req() request: Request,
      @Param("conversationId", new ParseUUIDPipe({ version: "4" })) id: string,
      @Param("keyId", new ParseUUIDPipe({ version: "4" })) keyId: string) {
    return this.conversations.acknowledgeGroupKey(requestActor(request), id.toLowerCase(), keyId.toLowerCase());
  }

  @Post(":conversationId/nonces")
  reserveNonces(@Req() request: Request, @Param("conversationId", new ParseUUIDPipe({ version: "4" })) id: string,
      @Body() body: ReserveChatNoncesDto) {
    requireChatFields(request.body, ["keyId", "clientMessageId", "attachmentId", "reactionMessageId", "nonces", "chunkedAttachment"]);
    return this.conversations.reserveNonces(requestActor(request), id.toLowerCase(), body);
  }

  @Post(":conversationId/attachment-chunk-nonces")
  @HttpCode(HttpStatus.NO_CONTENT)
  appendAttachmentNonces(@Req() request: Request, @Param("conversationId", new ParseUUIDPipe({ version: "4" })) id: string,
      @Body() body: AppendAttachmentNoncesDto) {
    requireChatFields(request.body, ["keyId", "clientMessageId", "attachmentId", "reservationId", "firstChunkIndex", "nonces"]);
    return this.conversations.appendAttachmentNonces(requestActor(request), id.toLowerCase(), body);
  }

  @Post(":conversationId/messages")
  @HttpCode(HttpStatus.CREATED)
  sendMessage(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: SendMessageDto,
  ): Promise<Record<string, unknown>> {
    requireChatFields(request.body, [
      "keyId", "clientMessageId", "packetKind", "nonce", "ciphertext", "attachmentIds", "contextNonce", "contextCiphertext",
    ]);
    return this.conversations.send(requestActor(request), conversationId.toLowerCase(), body);
  }

  @Put(":conversationId/messages/:messageId/reaction")
  react(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("messageId", new ParseUUIDPipe({ version: "4" })) messageId: string,
    @Body() body: MessageReactionDto,
  ) {
    requireChatFields(request.body, ["keyId", "clientMessageId", "nonce", "ciphertext"]);
    return this.conversations.react(requestActor(request), conversationId.toLowerCase(), messageId.toLowerCase(), body);
  }

  @Post(":conversationId/messages/:messageId/reaction-events")
  @HttpCode(HttpStatus.OK)
  appendReaction(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("messageId", new ParseUUIDPipe({ version: "4" })) messageId: string,
    @Body() body: MessageReactionDto,
  ) {
    requireChatFields(request.body, ["keyId", "clientMessageId", "nonce", "ciphertext"]);
    return this.conversations.react(requestActor(request), conversationId.toLowerCase(), messageId.toLowerCase(), body, true);
  }

  @Post(":conversationId/messages/:messageId/recall")
  @HttpCode(HttpStatus.OK)
  recall(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("messageId", new ParseUUIDPipe({ version: "4" })) messageId: string,
  ) {
    return this.conversations.recall(requestActor(request), conversationId.toLowerCase(), messageId.toLowerCase());
  }

  @Get(":conversationId/recalls")
  recalls(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Query("after") after: string | undefined,
  ) {
    if (after !== undefined && (!/^\d+$/.test(after) || !Number.isSafeInteger(Number(after)))) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    return this.conversations.recallsAfter(requestActor(request), conversationId.toLowerCase(), Number(after ?? 0));
  }

  @Post(":conversationId/reactions/query")
  @HttpCode(HttpStatus.OK)
  reactions(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: ListMessageReactionsDto,
  ) {
    return this.conversations.reactions(requestActor(request), conversationId.toLowerCase(), body.messageIds);
  }

  @Post(":conversationId/reaction-events/query")
  @HttpCode(HttpStatus.OK)
  reactionEvents(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Body() body: ListMessageReactionEventsDto,
  ) {
    return this.conversations.reactionEvents(requestActor(request), conversationId.toLowerCase(), body.messageIds, body.after ?? 0);
  }

  @Get(":conversationId/messages")
  messages(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Query("after") after: string | undefined,
    @Query("latest") latest: string | undefined,
    @Query("before") before: string | undefined,
    @Query("limit") limit: string | undefined,
    @Query("includeCalls") includeCalls?: string,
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
        includeCalls === "true",
      );
    }
    if (hasBeforePage) {
      return this.conversations.messagesBefore(
        requestActor(request),
        conversationId.toLowerCase(),
        Number(before),
        pageLimit,
        includeCalls === "true",
      );
    }
    return this.conversations.messagesAfter(
      requestActor(request),
      conversationId.toLowerCase(),
      after === undefined ? 0 : Number(after),
      includeCalls === "true",
    );
  }
}
