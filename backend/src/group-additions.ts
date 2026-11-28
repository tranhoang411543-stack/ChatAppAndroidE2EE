import { Body, Controller, Get, HttpCode, HttpStatus, Injectable, Param, ParseUUIDPipe, Post, Query, Req, UseGuards } from "@nestjs/common";
import { Type } from "class-transformer";
import { ArrayMaxSize, ArrayMinSize, IsArray, IsIn, IsUUID, ValidateNested } from "class-validator";
import { Request } from "express";
import { randomUUID } from "node:crypto";
import { QueryResult, QueryResultRow } from "pg";
import { AuthGuard } from "./auth.service";
import { AuthenticatedActor, badRequest, conflict, decodeBase64Url, decodeExact, forbidden, notFound, requestActor } from "./common";
import { MAX_GROUP_INVITEES, MAX_GROUP_MEMBERS, RecipientEnvelopeDto } from "./conversations";
import { DatabaseService } from "./database";
import { RealtimeService } from "./realtime";

type Kind = "EPOCH" | "MESSAGE" | "ATTACHMENT";
interface Row extends QueryResultRow { [key: string]: unknown }
interface QueryExecutor {
  query<T extends QueryResultRow = QueryResultRow>(sql: string, values?: unknown[]): Promise<QueryResult<T>>;
}

export class PrepareGroupAdditionDto {
  @IsUUID("4") operationId!: string;
  @IsArray() @ArrayMinSize(1) @ArrayMaxSize(MAX_GROUP_INVITEES) @IsUUID("4", { each: true }) memberUserIds!: string[];
}

export class StagedGroupEnvelopeDto extends RecipientEnvelopeDto {
  @IsIn(["EPOCH", "MESSAGE", "ATTACHMENT"]) kind!: Kind;
  @IsUUID("4") itemId!: string;
}

export class StageGroupAdditionDto {
  @IsArray() @ArrayMinSize(1) @ArrayMaxSize(200)
  @ValidateNested({ each: true }) @Type(() => StagedGroupEnvelopeDto)
  envelopes!: StagedGroupEnvelopeDto[];
}

@Injectable()
export class GroupAdditionService {
  constructor(private readonly db: DatabaseService, private readonly realtime: RealtimeService) {}

  async prepare(actor: AuthenticatedActor, conversationId: string, request: PrepareGroupAdditionDto): Promise<Record<string, unknown>> {
    const memberIds = request.memberUserIds.map((id) => id.toLowerCase()).sort();
    if (!memberIds.length || memberIds.length > MAX_GROUP_INVITEES || new Set(memberIds).size !== memberIds.length || memberIds.includes(actor.userId)) {
      throw badRequest("INVALID_GROUP_MEMBERS", "Danh sách thành viên không hợp lệ.");
    }
    return this.db.tx(async (client) => {
      const conversation = await this.lockGroup(client, conversationId, actor);
      await client.query("DELETE FROM group_member_additions WHERE expires_at < now() AND status = 'PREPARING'");
      await client.query("DELETE FROM group_member_additions WHERE status = 'COMPLETE' AND completed_at < now() - interval '1 day'");
      const prior = await client.query<Row>("SELECT * FROM group_member_additions WHERE id = $1 FOR UPDATE", [request.operationId]);
      if (prior.rowCount) {
        const op = prior.rows[0];
        this.requireOperationActor(op, actor, conversationId);
        if (JSON.stringify(op.member_user_ids) !== JSON.stringify(memberIds)) {
          throw conflict("GROUP_ADDITION_CHANGED", "Danh sách thành viên đã thay đổi.");
        }
        return this.prepareResponse(client, op);
      }
      await this.validateSelection(client, conversationId, actor.userId, memberIds);
      const version = Number(conversation.membership_version);
      const ownKey = await client.query(
        "SELECT 1 FROM conversation_key_epochs e JOIN conversation_key_envelopes k " +
        "ON k.conversation_id=e.conversation_id AND k.membership_version=e.membership_version " +
        "WHERE e.conversation_id=$1 AND e.membership_version=$2 AND k.recipient_device_id=$3",
        [conversationId, version, actor.deviceId],
      );
      if (!ownKey.rowCount) throw conflict("GROUP_KEY_UNAVAILABLE", "Chưa có khóa nhóm trên thiết bị này.");
      const coverage = await client.query<Row>(
        "SELECT COUNT(DISTINCT m.user_id)::int AS members, COUNT(DISTINCT d.user_id)::int AS users_with_devices, " +
        "COUNT(DISTINCT d.id)::int AS devices, COUNT(DISTINCT k.recipient_device_id)::int AS enveloped " +
        "FROM conversation_members m LEFT JOIN devices d ON d.user_id=m.user_id AND d.device_status='ACTIVE' " +
        "LEFT JOIN conversation_key_envelopes k ON k.conversation_id=m.conversation_id " +
        "AND k.membership_version=$2 AND k.recipient_device_id=d.id " +
        "WHERE m.conversation_id=$1 AND m.member_status='ACTIVE'", [conversationId, version],
      );
      const state = coverage.rows[0];
      if (!Number(state.devices) || Number(state.members) !== Number(state.users_with_devices) || Number(state.devices) !== Number(state.enveloped)) {
        throw conflict("CONVERSATION_KEYS_NOT_READY", "Nhóm chưa có đủ khóa thiết bị.");
      }
      const recipients = await this.devicesForUsers(client, memberIds, true);
      if (new Set(recipients.map((device) => String(device.user_id))).size !== memberIds.length) {
        throw conflict("RECIPIENT_DEVICE_UNAVAILABLE", "Một thành viên chưa có thiết bị sẵn sàng nhận khóa.");
      }
      await client.query(
        "INSERT INTO group_member_additions(id,conversation_id,actor_user_id,actor_device_id,membership_version,member_user_ids,expires_at) " +
        "VALUES($1,$2,$3,$4,$5,$6::uuid[],now()+interval '1 hour')",
        [request.operationId, conversationId, actor.userId, actor.deviceId, version, memberIds],
      );
      for (const recipient of recipients) {
        await client.query("INSERT INTO group_addition_recipients(operation_id,user_id,device_id,fingerprint) VALUES($1,$2,$3,$4)",
          [request.operationId, recipient.user_id, recipient.device_id, recipient.fingerprint]);
      }
      const op = (await client.query<Row>("SELECT * FROM group_member_additions WHERE id=$1", [request.operationId])).rows[0];
      return this.prepareResponse(client, op);
    });
  }

  async history(actor: AuthenticatedActor, conversationId: string, operationId: string, kind: Kind, afterId?: string): Promise<Array<Record<string, unknown>>> {
    await this.operation(this.db, actor, conversationId, operationId);
    let sql: string;
    if (kind === "EPOCH") {
      sql = "SELECT e.epoch_id AS id, e.membership_version FROM conversation_key_epochs e " +
        "WHERE e.conversation_id=$1 AND ($2::uuid IS NULL OR e.epoch_id>$2::uuid) ORDER BY e.epoch_id LIMIT 20";
    } else if (kind === "MESSAGE") {
      sql = "SELECT m.id, m.client_message_id, m.sender_device_id, m.membership_version, m.packet_kind, " +
        "k.ephemeral_public_key,k.hkdf_salt,k.nonce,k.encrypted_content_key FROM encrypted_messages m " +
        "LEFT JOIN message_key_envelopes k ON k.message_id=m.id AND k.recipient_device_id=$2 " +
        "WHERE m.conversation_id=$1 AND m.protocol_version=1 AND ($3::uuid IS NULL OR m.id>$3::uuid) ORDER BY m.id LIMIT 20";
    } else {
      sql = "SELECT a.id, a.uploader_device_id, a.membership_version, " +
        "k.ephemeral_public_key,k.hkdf_salt,k.nonce,k.encrypted_file_key AS encrypted_content_key FROM attachments a " +
        "LEFT JOIN attachment_key_envelopes k ON k.attachment_id=a.id AND k.recipient_device_id=$2 " +
        "WHERE a.conversation_id=$1 AND a.protocol_version=1 AND a.attachment_status='READY' " +
        "AND ($3::uuid IS NULL OR a.id>$3::uuid) ORDER BY a.id LIMIT 20";
    }
    const values = kind === "EPOCH" ? [conversationId, afterId || null] : [conversationId, actor.deviceId, afterId || null];
    const rows = (await this.db.query<Row>(sql, values)).rows;
    return rows.map((row) => {
      if (kind !== "EPOCH" && !row.ephemeral_public_key) {
        throw conflict("GROUP_HISTORY_KEY_UNAVAILABLE", "Thiết bị chưa có đủ khóa lịch sử để thêm thành viên.");
      }
      return {
        id: row.id, kind, membershipVersion: Number(row.membership_version),
        ...(kind === "EPOCH" ? {} : {
          clientMessageId: row.client_message_id, senderDeviceId: row.sender_device_id,
          uploaderDeviceId: row.uploader_device_id, packetKind: row.packet_kind,
          recipientEnvelope: this.envelopeResponse(row),
        }),
      };
    });
  }

  async stage(actor: AuthenticatedActor, conversationId: string, operationId: string, request: StageGroupAdditionDto): Promise<void> {
    if (!request.envelopes.length || request.envelopes.length > 200) throw badRequest("INVALID_GROUP_ENVELOPES", "Danh sách khóa không hợp lệ.");
    await this.db.tx(async (client) => {
      await this.operation(client, actor, conversationId, operationId, true);
      const own = await client.query<Row>("SELECT agreement_public_key FROM devices WHERE id=$1 AND user_id=$2 AND device_status='ACTIVE'", [actor.deviceId, actor.userId]);
      if (!own.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
      const recipients = await client.query<{ device_id: string }>("SELECT device_id FROM group_addition_recipients WHERE operation_id=$1", [operationId]);
      const allowed = new Set(recipients.rows.map((row) => row.device_id));
      const checked = new Set<string>();
      for (const item of request.envelopes) {
        if (!["EPOCH", "MESSAGE", "ATTACHMENT"].includes(item.kind)) throw badRequest("VALIDATION_FAILED", "Yêu cầu không hợp lệ.");
        const deviceId = item.recipientDeviceId.toLowerCase();
        if (!allowed.has(deviceId)) throw badRequest("RECIPIENT_ENVELOPES_MISMATCH", "Thiết bị nhận khóa không hợp lệ.");
        const cacheKey = item.kind + ":" + item.itemId;
        if (!checked.has(cacheKey)) {
          await this.requireHistoryItem(client, conversationId, actor.deviceId, item.kind, item.itemId.toLowerCase());
          checked.add(cacheKey);
        }
        const publicKey = decodeBase64Url(item.ephemeralPublicKey, 512, "ephemeralPublicKey");
        const salt = decodeExact(item.hkdfSalt, 32, "hkdfSalt");
        const nonce = decodeExact(item.nonce, 12, "nonce");
        const encrypted = decodeBase64Url(item.encryptedContentKey, 64, "encryptedContentKey");
        if ((item.kind === "EPOCH" && (encrypted.length !== 48 || !publicKey.equals(own.rows[0].agreement_public_key as Buffer))) ||
            (item.kind !== "EPOCH" && encrypted.length !== 32)) {
          throw badRequest("GROUP_KEY_ENVELOPE_INVALID", "Khóa bọc không hợp lệ.");
        }
        await client.query(
          "INSERT INTO group_addition_envelopes(id,operation_id,item_kind,item_id,recipient_device_id,ephemeral_public_key,hkdf_salt,nonce,encrypted_content_key) " +
          "VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9) ON CONFLICT(operation_id,item_kind,item_id,recipient_device_id) DO UPDATE SET " +
          "ephemeral_public_key=EXCLUDED.ephemeral_public_key,hkdf_salt=EXCLUDED.hkdf_salt,nonce=EXCLUDED.nonce,encrypted_content_key=EXCLUDED.encrypted_content_key",
          [randomUUID(), operationId, item.kind, item.itemId.toLowerCase(), deviceId, publicKey, salt, nonce, encrypted],
        );
      }
    });
  }

  async commit(actor: AuthenticatedActor, conversationId: string, operationId: string): Promise<void> {
    const recipients = await this.db.tx(async (client) => {
      const conversation = await this.lockGroup(client, conversationId, actor);
      const op = await this.operation(client, actor, conversationId, operationId, true, true);
      if (op.status === "COMPLETE") return null;
      if (Number(op.membership_version) !== Number(conversation.membership_version)) {
        throw conflict("MEMBERSHIP_VERSION_STALE", "Khóa nhóm đã thay đổi. Hãy thử lại.");
      }
      const members = (op.member_user_ids as string[]).map((id) => id.toLowerCase());
      await this.validateSelection(client, conversationId, actor.userId, members);
      const active = await this.devicesForUsers(client, members, true);
      const expected = await client.query<Row>("SELECT user_id,device_id,fingerprint FROM group_addition_recipients WHERE operation_id=$1 ORDER BY device_id", [operationId]);
      const snapshot = (rows: Row[]) => rows.map((row) => `${row.user_id}:${row.device_id}:${row.fingerprint}`).sort().join("|");
      if (new Set(active.map((row) => String(row.user_id))).size !== members.length || snapshot(active) !== snapshot(expected.rows)) {
        throw conflict("GROUP_RECIPIENT_DEVICES_CHANGED", "Thiết bị của thành viên đã thay đổi. Hãy thử lại.");
      }
      for (const [kind, table, predicate, idColumn] of [
        ["EPOCH", "conversation_key_epochs", "TRUE", "epoch_id"],
        ["MESSAGE", "encrypted_messages", "i.protocol_version=1", "id"],
        ["ATTACHMENT", "attachments", "i.protocol_version=1 AND i.attachment_status='READY'", "id"],
      ] as const) {
        const missing = await client.query(
          `SELECT 1 FROM ${table} i CROSS JOIN group_addition_recipients r ` +
          `LEFT JOIN group_addition_envelopes s ON s.operation_id=r.operation_id AND s.recipient_device_id=r.device_id ` +
          `AND s.item_kind=$3 AND s.item_id=i.${idColumn} ` +
          `WHERE i.conversation_id=$1 AND r.operation_id=$2 AND ${predicate} AND s.id IS NULL LIMIT 1`,
          [conversationId, operationId, kind],
        );
        if (missing.rowCount) throw conflict("GROUP_HISTORY_KEYS_INCOMPLETE", "Lịch sử nhóm vừa thay đổi. Hãy thử lại.");
      }
      for (const userId of members) {
        await client.query(
          "INSERT INTO conversation_members(conversation_id,user_id,member_role,member_status,joined_membership_version) " +
          "VALUES($1,$2,'MEMBER','ACTIVE',1) ON CONFLICT(conversation_id,user_id) DO UPDATE SET " +
          "member_role='MEMBER',member_status='ACTIVE',joined_membership_version=1,left_membership_version=NULL,updated_at=now() " +
          "WHERE conversation_members.member_status <> 'ACTIVE'", [conversationId, userId],
        );
      }
      await client.query(
        "INSERT INTO conversation_key_envelopes(conversation_id,membership_version,recipient_device_id,sender_device_id,ephemeral_public_key,hkdf_salt,nonce,encrypted_conversation_key,envelope_scheme) " +
        "SELECT $1,e.membership_version,s.recipient_device_id,$3,s.ephemeral_public_key,s.hkdf_salt,s.nonce,s.encrypted_content_key,2 " +
        "FROM group_addition_envelopes s JOIN conversation_key_epochs e ON e.epoch_id=s.item_id AND e.conversation_id=$1 " +
        "WHERE s.operation_id=$2 AND s.item_kind='EPOCH' " +
        "ON CONFLICT(conversation_id,membership_version,recipient_device_id) DO UPDATE SET " +
        "sender_device_id=EXCLUDED.sender_device_id,ephemeral_public_key=EXCLUDED.ephemeral_public_key," +
        "hkdf_salt=EXCLUDED.hkdf_salt,nonce=EXCLUDED.nonce,encrypted_conversation_key=EXCLUDED.encrypted_conversation_key," +
        "envelope_scheme=EXCLUDED.envelope_scheme", [conversationId, operationId, actor.deviceId],
      );
      await client.query(
        "INSERT INTO message_key_envelopes(id,message_id,recipient_device_id,ephemeral_public_key,hkdf_salt,nonce,encrypted_content_key) " +
        "SELECT s.id,s.item_id,s.recipient_device_id,s.ephemeral_public_key,s.hkdf_salt,s.nonce,s.encrypted_content_key " +
        "FROM group_addition_envelopes s WHERE s.operation_id=$1 AND s.item_kind='MESSAGE' " +
        "ON CONFLICT(message_id,recipient_device_id) DO UPDATE SET " +
        "ephemeral_public_key=EXCLUDED.ephemeral_public_key,hkdf_salt=EXCLUDED.hkdf_salt," +
        "nonce=EXCLUDED.nonce,encrypted_content_key=EXCLUDED.encrypted_content_key", [operationId],
      );
      await client.query(
        "INSERT INTO attachment_key_envelopes(id,attachment_id,recipient_device_id,ephemeral_public_key,hkdf_salt,nonce,encrypted_file_key) " +
        "SELECT s.id,s.item_id,s.recipient_device_id,s.ephemeral_public_key,s.hkdf_salt,s.nonce,s.encrypted_content_key " +
        "FROM group_addition_envelopes s WHERE s.operation_id=$1 AND s.item_kind='ATTACHMENT' " +
        "ON CONFLICT(attachment_id,recipient_device_id) DO UPDATE SET " +
        "ephemeral_public_key=EXCLUDED.ephemeral_public_key,hkdf_salt=EXCLUDED.hkdf_salt," +
        "nonce=EXCLUDED.nonce,encrypted_file_key=EXCLUDED.encrypted_file_key", [operationId],
      );
      await client.query("UPDATE group_member_additions SET status='COMPLETE',completed_at=now() WHERE id=$1", [operationId]);
      await client.query("DELETE FROM group_addition_envelopes WHERE operation_id=$1", [operationId]);
      await client.query("UPDATE conversations SET updated_at=now() WHERE id=$1", [conversationId]);
      return (await client.query<{ user_id: string }>("SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'", [conversationId])).rows.map((row) => row.user_id);
    });
    if (recipients) this.realtime.publishGroupMembersChanged(conversationId, recipients);
  }

  private async lockGroup(client: QueryExecutor, conversationId: string, actor: AuthenticatedActor): Promise<Row> {
    const result = await client.query<Row>("SELECT * FROM conversations WHERE id=$1 FOR UPDATE", [conversationId]);
    const group = result.rows[0];
    if (!group) throw notFound("CONVERSATION_NOT_FOUND");
    if (group.conversation_type !== "GROUP" || group.conversation_status !== "ACTIVE") throw conflict("GROUP_UNAVAILABLE", "Nhóm không còn hoạt động.");
    const member = await client.query(
      "SELECT 1 FROM conversation_members WHERE conversation_id=$1 AND user_id=$2 " +
      "AND member_status='ACTIVE'",
      [conversationId, actor.userId],
    );
    if (!member.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
    return group;
  }

  private async validateSelection(client: QueryExecutor, conversationId: string, actorId: string, memberIds: string[]): Promise<void> {
    const current = await client.query<{ user_id: string }>("SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'", [conversationId]);
    if (current.rows.length + memberIds.length > MAX_GROUP_MEMBERS) throw conflict("GROUP_MEMBER_LIMIT_EXCEEDED", `Nhóm chỉ cho phép tối đa ${MAX_GROUP_MEMBERS} thành viên`);
    const existing = await client.query("SELECT 1 FROM conversation_members WHERE conversation_id=$1 AND user_id=ANY($2::uuid[]) AND member_status='ACTIVE' LIMIT 1", [conversationId, memberIds]);
    if (existing.rowCount) throw conflict("GROUP_MEMBER_ALREADY_PRESENT", "Một người đã có trong nhóm.");
    const valid = await client.query<{ id: string }>(
      "SELECT u.id FROM user_accounts u JOIN friendships f ON f.user_low_id=LEAST($1::uuid,u.id) " +
      "AND f.user_high_id=GREATEST($1::uuid,u.id) AND f.friendship_status='ACCEPTED' " +
      "WHERE u.id=ANY($2::uuid[]) AND u.account_status='ACTIVE' ORDER BY u.id FOR SHARE OF u,f", [actorId, memberIds],
    );
    if (valid.rows.length !== memberIds.length) throw forbidden("CONVERSATION_MEMBER_NOT_A_FRIEND");
  }

  private async devicesForUsers(client: QueryExecutor, memberIds: string[], lock: boolean): Promise<Row[]> {
    return (await client.query<Row>(
      "SELECT d.id AS device_id,d.user_id,d.key_version,d.fingerprint,d.agreement_public_key,d.signing_public_key,d.public_key_signature " +
      "FROM devices d WHERE d.user_id=ANY($1::uuid[]) AND d.device_status='ACTIVE' ORDER BY d.id" + (lock ? " FOR SHARE" : ""), [memberIds],
    )).rows;
  }

  private async prepareResponse(client: QueryExecutor, op: Row): Promise<Record<string, unknown>> {
    const recipients = await client.query<Row>(
      "SELECT d.id AS device_id,d.user_id,d.key_version,d.fingerprint,d.agreement_public_key,d.signing_public_key,d.public_key_signature " +
      "FROM group_addition_recipients r JOIN devices d ON d.id=r.device_id WHERE r.operation_id=$1 ORDER BY d.id", [op.id],
    );
    return { operationId: op.id, membershipVersion: Number(op.membership_version), completed: op.status === "COMPLETE",
      devices: recipients.rows.map((row) => this.deviceResponse(row)) };
  }

  private deviceResponse(row: Row): Record<string, unknown> {
    return { deviceId: row.device_id, userId: row.user_id, keyVersion: Number(row.key_version), fingerprint: row.fingerprint,
      agreementPublicKey: Buffer.from(row.agreement_public_key as Buffer).toString("base64url"),
      signingPublicKey: Buffer.from(row.signing_public_key as Buffer).toString("base64url"),
      publicKeySignature: Buffer.from(row.public_key_signature as Buffer).toString("base64url") };
  }

  private envelopeResponse(row: Row): Record<string, string> {
    return { ephemeralPublicKey: Buffer.from(row.ephemeral_public_key as Buffer).toString("base64url"),
      hkdfSalt: Buffer.from(row.hkdf_salt as Buffer).toString("base64url"), nonce: Buffer.from(row.nonce as Buffer).toString("base64url"),
      encryptedContentKey: Buffer.from(row.encrypted_content_key as Buffer).toString("base64url") };
  }

  private requireOperationActor(op: Row, actor: AuthenticatedActor, conversationId: string): void {
    if (op.conversation_id !== conversationId || op.actor_user_id !== actor.userId || op.actor_device_id !== actor.deviceId) {
      throw forbidden("CONVERSATION_ACCESS_DENIED");
    }
  }

  private async operation(client: QueryExecutor, actor: AuthenticatedActor, conversationId: string, operationId: string,
      lock = false, allowComplete = false): Promise<Row> {
    const result = await client.query<Row>("SELECT * FROM group_member_additions WHERE id=$1" + (lock ? " FOR UPDATE" : ""), [operationId]);
    const op = result.rows[0];
    if (!op) throw notFound("GROUP_ADDITION_NOT_FOUND");
    this.requireOperationActor(op, actor, conversationId);
    const member = await client.query(
      "SELECT 1 FROM conversations c JOIN conversation_members m ON m.conversation_id=c.id " +
      "WHERE c.id=$1 AND c.conversation_type='GROUP' AND c.conversation_status='ACTIVE' " +
      "AND m.user_id=$2 AND m.member_status='ACTIVE'",
      [conversationId, actor.userId],
    );
    if (!member.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
    if (op.status === "COMPLETE" && allowComplete) return op;
    if (op.status !== "PREPARING" || new Date(String(op.expires_at)).getTime() <= Date.now()) {
      throw conflict("GROUP_ADDITION_EXPIRED", "Thao tác thêm thành viên đã hết hạn.");
    }
    return op;
  }

  private async requireHistoryItem(client: QueryExecutor, conversationId: string, actorDeviceId: string, kind: Kind, itemId: string): Promise<void> {
    let sql: string;
    if (kind === "EPOCH") {
      sql = "SELECT 1 FROM conversation_key_epochs WHERE conversation_id=$1 AND epoch_id=$2";
    } else if (kind === "MESSAGE") {
      sql = "SELECT 1 FROM encrypted_messages i JOIN message_key_envelopes k ON k.message_id=i.id AND k.recipient_device_id=$2 " +
        "WHERE i.conversation_id=$1 AND i.id=$3 AND i.protocol_version=1";
    } else {
      sql = "SELECT 1 FROM attachments i JOIN attachment_key_envelopes k ON k.attachment_id=i.id AND k.recipient_device_id=$2 " +
        "WHERE i.conversation_id=$1 AND i.id=$3 AND i.protocol_version=1 AND i.attachment_status='READY'";
    }
    const values = kind === "EPOCH" ? [conversationId, itemId] : [conversationId, actorDeviceId, itemId];
    const result = await client.query(sql, values);
    if (!result.rowCount) throw conflict("GROUP_HISTORY_KEY_UNAVAILABLE", "Thiết bị chưa có đủ khóa lịch sử.");
  }
}

@Controller("v1/conversations")
@UseGuards(AuthGuard)
export class GroupAdditionController {
  constructor(private readonly additions: GroupAdditionService) {}

  @Post(":conversationId/member-additions") @HttpCode(HttpStatus.OK)
  prepare(@Req() req: Request, @Param("conversationId", new ParseUUIDPipe({version:"4"})) conversationId: string,
      @Body() body: PrepareGroupAdditionDto): Promise<Record<string, unknown>> {
    return this.additions.prepare(requestActor(req), conversationId.toLowerCase(), body);
  }

  @Get(":conversationId/member-additions/:operationId/history")
  history(@Req() req: Request, @Param("conversationId", new ParseUUIDPipe({version:"4"})) conversationId: string,
      @Param("operationId", new ParseUUIDPipe({version:"4"})) operationId: string,
      @Query("kind") kind: string, @Query("afterId") afterId?: string): Promise<Array<Record<string, unknown>>> {
    if (!["EPOCH", "MESSAGE", "ATTACHMENT"].includes(kind) || (afterId && !/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(afterId))) {
      throw badRequest("VALIDATION_FAILED", "Yêu cầu không hợp lệ.");
    }
    return this.additions.history(requestActor(req), conversationId.toLowerCase(), operationId.toLowerCase(), kind as Kind, afterId?.toLowerCase());
  }

  @Post(":conversationId/member-additions/:operationId/envelopes") @HttpCode(HttpStatus.NO_CONTENT)
  stage(@Req() req: Request, @Param("conversationId", new ParseUUIDPipe({version:"4"})) conversationId: string,
      @Param("operationId", new ParseUUIDPipe({version:"4"})) operationId: string, @Body() body: StageGroupAdditionDto): Promise<void> {
    return this.additions.stage(requestActor(req), conversationId.toLowerCase(), operationId.toLowerCase(), body);
  }

  @Post(":conversationId/member-additions/:operationId/commit") @HttpCode(HttpStatus.NO_CONTENT)
  commit(@Req() req: Request, @Param("conversationId", new ParseUUIDPipe({version:"4"})) conversationId: string,
      @Param("operationId", new ParseUUIDPipe({version:"4"})) operationId: string): Promise<void> {
    return this.additions.commit(requestActor(req), conversationId.toLowerCase(), operationId.toLowerCase());
  }
}
