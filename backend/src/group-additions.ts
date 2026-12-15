import { Body, Controller, HttpCode, HttpStatus, Injectable, Param, ParseUUIDPipe, Post, Req, UseGuards } from "@nestjs/common";
import { Type } from "class-transformer";
import { ArrayMaxSize, ArrayMinSize, IsArray, IsUUID, ValidateNested } from "class-validator";
import { Request } from "express";
import { createHash } from "node:crypto";
import { QueryResult, QueryResultRow } from "pg";
import { AuthGuard } from "./auth.service";
import { AuthenticatedActor, badRequest, conflict, forbidden, notFound, requestActor } from "./common";
import { MAX_GROUP_INVITEES, MAX_GROUP_MEMBERS, RecipientEnvelopeDto } from "./conversations";
import { DatabaseService } from "./database";
import { RealtimeService } from "./realtime";

import {
  GROUP_ENVELOPE_FIELDS, groupEnvelopeFields, lockActiveChatDevice, publicDeviceBundle, requireChatFields,
  requireGroupKeyCoverage, WritableChat,
} from "./chat-keys";
interface Row extends QueryResultRow { [key: string]: unknown }
interface QueryExecutor {
  query<T extends QueryResultRow = QueryResultRow>(sql: string, values?: unknown[]): Promise<QueryResult<T>>;
}

export class PrepareGroupAdditionDto {
  @IsUUID("4") operationId!: string;
  @IsArray() @ArrayMinSize(1) @ArrayMaxSize(MAX_GROUP_INVITEES) @IsUUID("4", { each: true }) memberUserIds!: string[];
}

export class CommitGroupAdditionDto {
  @IsUUID("4") keyId!: string;

  @IsArray() @ArrayMinSize(1) @ArrayMaxSize(MAX_GROUP_INVITEES)
  @ValidateNested({ each: true }) @Type(() => RecipientEnvelopeDto)
  recipientEnvelopes!: RecipientEnvelopeDto[];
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
      const keyId = conversation.active_key_id;
      await this.requireOwnEnvelope(client, keyId, actor.deviceId);
      await requireGroupKeyCoverage(client, conversation);
      const recipients = await this.devicesForUsers(client, memberIds, true);
      if (new Set(recipients.map((device) => String(device.user_id))).size !== memberIds.length) {
        throw conflict("RECIPIENT_DEVICE_UNAVAILABLE", "Một thành viên chưa có thiết bị sẵn sàng nhận khóa.");
      }
      await client.query(
        "INSERT INTO group_member_additions(id,conversation_id,actor_user_id,actor_device_id,key_id,member_user_ids,expires_at) " +
        "VALUES($1,$2,$3,$4,$5,$6::uuid[],now()+interval '1 hour')",
        [request.operationId, conversationId, actor.userId, actor.deviceId, keyId, memberIds],
      );
      for (const recipient of recipients) {
        await client.query("INSERT INTO group_addition_recipients(operation_id,user_id,device_id,fingerprint) VALUES($1,$2,$3,$4)",
          [request.operationId, recipient.user_id, recipient.device_id, recipient.fingerprint]);
      }
      const op = (await client.query<Row>("SELECT * FROM group_member_additions WHERE id=$1", [request.operationId])).rows[0];
      return this.prepareResponse(client, op);
    });
  }

  async commit(actor: AuthenticatedActor, conversationId: string, operationId: string,
      request: CommitGroupAdditionDto): Promise<void> {
    const keyId = request.keyId.toLowerCase();
    const envelopes = request.recipientEnvelopes.map((envelope) => ({
      deviceId: envelope.recipientDeviceId.toLowerCase(),
      fields: groupEnvelopeFields(envelope),
    })).sort((a, b) => a.deviceId.localeCompare(b.deviceId));
    const digest = createHash("sha256").update(JSON.stringify(envelopes)).digest();
    const recipients = await this.db.tx(async (client) => {
      const conversation = await this.lockGroup(client, conversationId, actor);
      const { rows: [op] } = await client.query<Row>("SELECT * FROM group_member_additions WHERE id=$1 FOR UPDATE", [operationId]);
      if (!op) throw notFound("GROUP_ADDITION_NOT_FOUND");
      this.requireOperationActor(op, actor, conversationId);
      if (keyId !== op.key_id || keyId !== conversation.active_key_id) {
        throw conflict("GROUP_ADDITION_CHANGED", "Yêu cầu không khớp với khóa của nhóm.");
      }
      if (op.status === "COMPLETE") {
        if (!(op.commit_digest as Buffer).equals(digest)) {
          throw conflict("GROUP_ADDITION_CHANGED", "Dữ liệu thêm thành viên đã thay đổi.");
        }
        return null;
      }
      if (new Date(String(op.expires_at)).getTime() <= Date.now()) {
        throw conflict("GROUP_ADDITION_EXPIRED", "Thao tác thêm thành viên đã hết hạn.");
      }
      await this.requireOwnEnvelope(client, keyId, actor.deviceId);
      const members = (op.member_user_ids as string[]).map((id) => id.toLowerCase());
      await this.validateSelection(client, conversationId, actor.userId, members);
      const active = await this.devicesForUsers(client, members, true);
      const expected = await client.query<Row>("SELECT user_id,device_id,fingerprint FROM group_addition_recipients WHERE operation_id=$1 ORDER BY device_id", [operationId]);
      const snapshot = (rows: Row[]) => rows.map((row) => `${row.user_id}:${row.device_id}:${row.fingerprint}`).sort().join("|");
      if (new Set(active.map((row) => String(row.user_id))).size !== members.length || snapshot(active) !== snapshot(expected.rows)) {
        throw conflict("GROUP_RECIPIENT_DEVICES_CHANGED", "Thiết bị của thành viên đã thay đổi. Hãy thử lại.");
      }
      const deviceIds = active.map((row) => String(row.device_id)).sort((a, b) => a.localeCompare(b));
      const provided = envelopes.map((envelope) => envelope.deviceId);
      if (provided.length !== deviceIds.length || provided.some((id, index) => id !== deviceIds[index])) {
        throw badRequest("RECIPIENT_ENVELOPES_MISMATCH", "Hãy cấp khóa cho đúng thiết bị của người được thêm.");
      }
      for (const userId of members) {
        await client.query(
          "INSERT INTO conversation_members(conversation_id,user_id,member_role,member_status) " +
          "VALUES($1,$2,'MEMBER','ACTIVE') ON CONFLICT(conversation_id,user_id) DO UPDATE SET " +
          "member_role='MEMBER',member_status='ACTIVE',updated_at=now() " +
          "WHERE conversation_members.member_status <> 'ACTIVE'", [conversationId, userId],
        );
      }
      for (const envelope of envelopes) {
        await client.query(
          "INSERT INTO conversation_key_envelopes(key_id,recipient_device_id,sender_device_id,hkdf_salt,nonce,encrypted_conversation_key) " +
          "VALUES($1,$2,$3,$4,$5,$6)", [keyId, envelope.deviceId, actor.deviceId, ...envelope.fields],
        );
      }
      await client.query("UPDATE group_member_additions SET status='COMPLETE',completed_at=now(),commit_digest=$2 WHERE id=$1",
        [operationId, digest]);
      await client.query("UPDATE conversations SET updated_at=now() WHERE id=$1", [conversationId]);
      return (await client.query<{ user_id: string }>("SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'", [conversationId])).rows.map((row) => row.user_id);
    });
    if (recipients) this.realtime.publishGroupMembersChanged(conversationId, recipients);
  }

  private async lockGroup(client: QueryExecutor, conversationId: string, actor: AuthenticatedActor): Promise<WritableChat> {
    await lockActiveChatDevice(client, actor);
    const result = await client.query<WritableChat>("SELECT * FROM conversations WHERE id=$1 FOR UPDATE", [conversationId]);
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
    return { operationId: op.id, keyId: op.key_id, completed: op.status === "COMPLETE",
      devices: recipients.rows.map(publicDeviceBundle) };
  }

  private async requireOwnEnvelope(client: QueryExecutor, keyId: string | null, deviceId: string): Promise<void> {
    const envelope = await client.query(
      "SELECT 1 FROM conversation_key_envelopes WHERE key_id=$1 AND recipient_device_id=$2", [keyId, deviceId],
    );
    if (!envelope.rowCount) throw conflict("GROUP_KEY_UNAVAILABLE", "Chưa có khóa nhóm trên thiết bị này.");
  }

  private requireOperationActor(op: Row, actor: AuthenticatedActor, conversationId: string): void {
    if (op.conversation_id !== conversationId || op.actor_user_id !== actor.userId || op.actor_device_id !== actor.deviceId) {
      throw forbidden("CONVERSATION_ACCESS_DENIED");
    }
  }

}

@Controller("v1/conversations")
@UseGuards(AuthGuard)
export class GroupAdditionController {
  constructor(private readonly additions: GroupAdditionService) {}

  @Post(":conversationId/member-additions") @HttpCode(HttpStatus.OK)
  prepare(@Req() req: Request, @Param("conversationId", new ParseUUIDPipe({version:"4"})) conversationId: string,
      @Body() body: PrepareGroupAdditionDto): Promise<Record<string, unknown>> {
    requireChatFields(req.body, ["operationId", "memberUserIds"]);
    return this.additions.prepare(requestActor(req), conversationId.toLowerCase(), body);
  }

  @Post(":conversationId/member-additions/:operationId/commit") @HttpCode(HttpStatus.NO_CONTENT)
  commit(@Req() req: Request, @Param("conversationId", new ParseUUIDPipe({version:"4"})) conversationId: string,
      @Param("operationId", new ParseUUIDPipe({version:"4"})) operationId: string,
      @Body() body: CommitGroupAdditionDto): Promise<void> {
    requireChatFields(req.body, ["keyId", "recipientEnvelopes"]);
    for (const envelope of req.body.recipientEnvelopes) requireChatFields(envelope, GROUP_ENVELOPE_FIELDS);
    return this.additions.commit(requestActor(req), conversationId.toLowerCase(), operationId.toLowerCase(), body);
  }
}
