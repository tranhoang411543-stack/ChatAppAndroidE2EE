import {
  Body, Controller, Get, HttpCode, HttpStatus, Injectable, Logger, OnModuleDestroy, OnModuleInit,
  Param, ParseUUIDPipe, Post, Req, UseGuards,
} from "@nestjs/common";
import { IsBoolean, IsEnum, IsOptional, IsString, IsUUID, MaxLength } from "class-validator";
import { createHmac, randomUUID } from "node:crypto";
import { Request } from "express";
import { AuthGuard } from "./auth.service";
import { ChatSql, lockActiveChatDevice, lockWritableChat } from "./chat-keys";
import { AuthenticatedActor, badRequest, conflict, decodeBase64Url, forbidden, notFound, requestActor } from "./common";
import { DatabaseService } from "./database";
import { PushNotificationService } from "./push-notifications";
import { RealtimeService } from "./realtime";

enum MediaKind {
  AUDIO = "AUDIO",
  VIDEO = "VIDEO",
}

export class DirectCallAttemptDto {
  @IsUUID("4") callId!: string;
  @IsUUID("4") conversationId!: string;
  @IsEnum(MediaKind) mediaKind!: MediaKind;
}

export class StartDirectCallDto extends DirectCallAttemptDto {
  @IsUUID("4") keyId!: string;
  @IsString() @MaxLength(65536) offer!: string;
}

export class AnswerDirectCallDto {
  @IsString() @MaxLength(65536) answer!: string;
}

export class CallConnectionDto {
  @IsOptional() @IsBoolean() connected?: boolean;
}

export class EndDirectCallDto extends CallConnectionDto {
  @IsOptional() @IsBoolean() failed?: boolean;
  @IsOptional() @IsBoolean() declineRingingOnly?: boolean;
}

type CallOutcome = "COMPLETED" | "CANCELLED" | "DECLINED" | "MISSED" | "FAILED" | "BUSY";

interface CallRow {
  id: string;
  conversation_id: string;
  key_id: string;
  caller_user_id: string;
  callee_user_id: string;
  caller_device_id: string;
  callee_device_id: string;
  caller_name: string;
  media_kind: MediaKind;
  state: "RINGING" | "ACTIVE" | "DECLINED" | "ENDED";
  live: boolean;
  connected_at: Date | null;
  last_seen_at: Date;
  expires_at: Date;
  history_outcome: CallOutcome | null;
  history_id?: string;
  offer: Buffer | null;
  answer: Buffer | null;
}

const LIVE = "expires_at>now() AND (state='RINGING' OR " +
  "(state='ACTIVE' AND LEAST(caller_seen_at,callee_seen_at)>now()-interval '70 seconds'))";
const CALL_FIELDS = "direct_calls.*, (" + LIVE + ") AS live, " +
  "LEAST(caller_seen_at,callee_seen_at) AS last_seen_at, " +
  "(SELECT display_name FROM user_accounts WHERE id=caller_user_id) AS caller_name, " +
  "(SELECT outcome FROM direct_call_history WHERE call_id=direct_calls.id) AS history_outcome";

function decodeCallSignal(value: string): Buffer {
  const signal = decodeBase64Url(value, 49152, "signal");
  if (signal.length < 29) throw badRequest("CALL_SIGNAL_INVALID", "Tín hiệu cuộc gọi không hợp lệ.");
  return signal;
}

@Injectable()
export class DirectCallService implements OnModuleInit, OnModuleDestroy {
  private readonly logger = new Logger(DirectCallService.name);
  private cleanup?: NodeJS.Timeout;
  private sweeping = false;

  constructor(private readonly db: DatabaseService, private readonly realtime: RealtimeService,
    private readonly pushNotifications: PushNotificationService) {}

  onModuleInit(): void {
    this.cleanup = setInterval(() => {
      void this.expirePendingCalls();
    }, 15_000);
    this.cleanup.unref();
  }

  onModuleDestroy(): void {
    if (this.cleanup) clearInterval(this.cleanup);
  }

  iceConfiguration(actor: AuthenticatedActor) {
    const stun = this.iceUrls(process.env.CHATAPP_CALL_STUN_URLS, /^stuns?:/i);
    const turn = this.iceUrls(process.env.CHATAPP_CALL_TURN_URLS, /^turns?:/i);
    const secret = process.env.CHATAPP_CALL_TURN_SECRET;
    const servers: Array<{ urls: string[]; username?: string; credential?: string }> = [];
    if (stun.length) servers.push({ urls: stun });
    if (turn.length && secret) {
      const username = (Math.floor(Date.now() / 1000) + 3 * 60 * 60) + ":" + actor.userId;
      const credential = createHmac("sha1", secret).update(username).digest("base64");
      servers.push({ urls: turn, username, credential });
    }
    return { iceServers: servers };
  }

  async start(actor: AuthenticatedActor, request: StartDirectCallDto) {
    const conversationId = request.conversationId.toLowerCase();
    const keyId = request.keyId.toLowerCase();
    const callId = request.callId.toLowerCase();
    const offer = decodeCallSignal(request.offer);
    const result = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const conversation = await lockWritableChat(client, actor, conversationId);
      if (conversation.conversation_type !== "DIRECT") {
        throw badRequest("DIRECT_CALL_REQUIRED", "Chỉ hỗ trợ gọi trong chat riêng.");
      }
      const { rows: [existing] } = await client.query<CallRow>(
        "SELECT " + CALL_FIELDS + " FROM direct_calls WHERE id=$1", [callId],
      );
      if (existing) {
        if (existing.caller_device_id !== actor.deviceId || existing.caller_user_id !== actor.userId ||
            existing.conversation_id !== conversationId || existing.key_id !== keyId ||
            existing.media_kind !== request.mediaKind || (existing.live && !existing.offer?.equals(offer))) {
          throw conflict("CALL_ID_REUSED", "Cuộc gọi này đã được tạo trước đó.");
        }
        return { row: existing, notify: false };
      }
      const recorded = await client.query("SELECT 1 FROM direct_call_history WHERE call_id=$1", [callId]);
      if (recorded.rowCount) throw conflict("CALL_ID_REUSED", "Cuộc gọi này đã được tạo trước đó.");
      if (conversation.active_key_id !== keyId) {
        throw conflict("CHAT_KEY_CHANGED", "Khóa cuộc trò chuyện đã thay đổi. Hãy gọi lại.");
      }
      const { rows: [peer] } = await client.query<{ user_id: string; device_id: string }>(
        "SELECT m.user_id,d.id AS device_id FROM conversation_members m " +
        "JOIN devices d ON d.user_id=m.user_id AND d.device_status='ACTIVE' " +
        "WHERE m.conversation_id=$1 AND m.user_id<>$2 AND m.member_status='ACTIVE' FOR SHARE OF d",
        [conversationId, actor.userId],
      );
      if (!peer) throw conflict("CALL_PEER_UNAVAILABLE", "Người nhận chưa có thiết bị sẵn sàng.");
      const participants = [actor.userId, peer.user_id].sort();
      for (const userId of participants) {
        await client.query("SELECT pg_advisory_xact_lock(hashtextextended($1, 618130))", [userId]);
      }
      const { rows: [busy] } = await client.query<{ caller_busy: boolean; callee_busy: boolean }>(
        "SELECT COALESCE(bool_or($1 IN (caller_user_id,callee_user_id)),false) AS caller_busy," +
        "COALESCE(bool_or($2 IN (caller_user_id,callee_user_id)),false) AS callee_busy FROM direct_calls WHERE " + LIVE +
        " AND (caller_user_id IN ($1,$2) OR callee_user_id IN ($1,$2))",
        [actor.userId, peer.user_id],
      );
      if (busy.caller_busy) throw conflict("CALL_BUSY", "Bạn đang có cuộc gọi.");
      const historyId = busy.callee_busy ? await this.recordHistory(client, {
        id: callId, conversation_id: conversationId, caller_device_id: actor.deviceId, media_kind: request.mediaKind,
      }, "BUSY") : undefined;
      const { rows: [row] } = await client.query<CallRow>(
        "INSERT INTO direct_calls(id,conversation_id,key_id,caller_user_id,callee_user_id,caller_device_id," +
        "callee_device_id,media_kind,state,offer,expires_at) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9::varchar,$10," +
        "CASE WHEN $9::varchar='RINGING' THEN now()+interval '45 seconds' ELSE now() END) " +
        "RETURNING " + CALL_FIELDS,
        [callId, conversationId, keyId, actor.userId, peer.user_id, actor.deviceId, peer.device_id, request.mediaKind,
          busy.callee_busy ? "ENDED" : "RINGING", busy.callee_busy ? null : offer],
      );
      return { row: { ...row, history_id: historyId }, notify: !busy.callee_busy };
    });
    if (result.notify) {
      this.notify(result.row);
      this.pushCall(result.row, "call.incoming");
    }
    this.notifyHistory(result.row);
    return this.snapshot(result.row);
  }

  async incoming(actor: AuthenticatedActor) {
    const { rows: [row] } = await this.db.query<CallRow>(
      "SELECT " + CALL_FIELDS + " FROM direct_calls WHERE callee_user_id=$1 AND callee_device_id=$2 " +
      "AND state='RINGING' AND expires_at>now() ORDER BY created_at DESC LIMIT 1",
      [actor.userId, actor.deviceId],
    );
    return { call: row && await this.eligible(this.db, row) ? this.snapshot(row) : null };
  }

  async cancelBeforeRinging(actor: AuthenticatedActor, request: DirectCallAttemptDto): Promise<void> {
    const conversationId = request.conversationId.toLowerCase();
    const callId = request.callId.toLowerCase();
    const event = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const conversation = await lockWritableChat(client, actor, conversationId);
      if (conversation.conversation_type !== "DIRECT") {
        throw badRequest("DIRECT_CALL_REQUIRED", "Chỉ hỗ trợ gọi trong chat riêng.");
      }
      const active = await client.query("SELECT 1 FROM direct_calls WHERE id=$1", [callId]);
      if (active.rowCount) throw conflict("CALL_ID_REUSED", "Cuộc gọi này đã được tạo trước đó.");
      const { rows: [saved] } = await client.query<{
        conversation_id: string; sender_device_id: string; media_kind: MediaKind; outcome: CallOutcome;
      }>("SELECT conversation_id,sender_device_id,media_kind,outcome FROM direct_call_history WHERE call_id=$1", [callId]);
      if (saved) {
        if (saved.conversation_id !== conversationId || saved.sender_device_id !== actor.deviceId ||
            saved.media_kind !== request.mediaKind || saved.outcome !== "CANCELLED") {
          throw conflict("CALL_ID_REUSED", "Cuộc gọi này đã được tạo trước đó.");
        }
        return null;
      }
      const historyId = await this.recordHistory(client, {
        id: callId, conversation_id: conversationId, caller_device_id: actor.deviceId, media_kind: request.mediaKind,
      }, "CANCELLED");
      const { rows } = await client.query<{ user_id: string }>(
        "SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'", [conversationId],
      );
      return { historyId, users: rows.map(({ user_id }) => user_id) };
    });
    if (event) this.realtime.publishMessage(event.historyId, conversationId, event.users);
  }

  async refresh(actor: AuthenticatedActor, id: string, request: CallConnectionDto = {}) {
    const result = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const row = await this.participant(client, actor, id);
      if (row.state === "ENDED" || row.state === "DECLINED") return { row, finished: false };
      if (!row.live) {
        const finished = await this.expire(client, row);
        return { row: { ...finished, state: row.state }, finished: true };
      }
      if (!await this.eligible(client, row)) {
        return { row: await this.finish(client, row, "FAILED"), finished: true };
      }
      if (row.state === "ACTIVE") {
        const caller = row.caller_device_id === actor.deviceId;
        await client.query(
          "UPDATE direct_calls SET caller_seen_at=CASE WHEN $2 THEN now() ELSE caller_seen_at END," +
          "callee_seen_at=CASE WHEN $2 THEN callee_seen_at ELSE now() END," +
          "connected_at=CASE WHEN $3 THEN COALESCE(connected_at, now()) ELSE connected_at END WHERE id=$1",
          [id, caller, request.connected === true],
        );
      }
      return { row, finished: false };
    });
    if (result.finished) this.notifyFinished(result.row);
    return this.snapshot(result.row);
  }

  async answer(actor: AuthenticatedActor, id: string, request: AnswerDirectCallDto) {
    const answer = decodeCallSignal(request.answer);
    const result = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const row = await this.participant(client, actor, id);
      if (row.callee_device_id !== actor.deviceId) throw forbidden("CALL_CALLEE_REQUIRED");
      if (!row.live || !await this.eligible(client, row)) {
        throw conflict("CALL_ENDED", "Cuộc gọi đã kết thúc.");
      }
      if (row.state === "ACTIVE") {
        if (!row.answer?.equals(answer)) throw conflict("CALL_ALREADY_ANSWERED", "Cuộc gọi đã được chấp nhận.");
        return { row, notify: false };
      }
      const { rows: [answered] } = await client.query<CallRow>(
        "UPDATE direct_calls SET state='ACTIVE',answer=$2,expires_at=now()+interval '2 hours'," +
        "caller_seen_at=now(),callee_seen_at=now() WHERE id=$1 RETURNING " + CALL_FIELDS,
        [id, answer],
      );
      return { row: answered, notify: true };
    });
    if (result.notify) this.notify(result.row);
    return this.snapshot(result.row);
  }

  async end(actor: AuthenticatedActor, id: string, request: EndDirectCallDto = {}): Promise<void> {
    const ended = await this.db.tx(async (client) => {
      await lockActiveChatDevice(client, actor);
      const row = await this.participant(client, actor, id);
      if (request.declineRingingOnly) {
        if (row.callee_device_id !== actor.deviceId) throw forbidden("CALL_CALLEE_REQUIRED");
        if (row.state !== "RINGING") return null;
        return row.live ? this.finish(client, row, "DECLINED") : this.expire(client, row);
      }
      if (row.state === "ENDED" || row.state === "DECLINED") return null;
      if (!row.live) return this.expire(client, row);
      if (request.failed || row.state === "ACTIVE") {
        return this.finish(client, row, "FAILED", request.connected === true);
      }
      return this.finish(client, row, row.callee_device_id === actor.deviceId ? "DECLINED" : "CANCELLED");
    });
    if (ended) this.notifyFinished(ended);
  }

  private async participant(client: ChatSql, actor: AuthenticatedActor, id: string): Promise<CallRow> {
    const { rows: [row] } = await client.query<CallRow>(
      "SELECT " + CALL_FIELDS + " FROM direct_calls WHERE id=$1 AND (" +
      "(caller_user_id=$2 AND caller_device_id=$3) OR (callee_user_id=$2 AND callee_device_id=$3)) FOR UPDATE",
      [id, actor.userId, actor.deviceId],
    );
    if (!row) throw notFound("CALL_NOT_FOUND");
    return row;
  }

  private async eligible(client: ChatSql, call: CallRow): Promise<boolean> {
    const result = await client.query(
      "SELECT 1 FROM conversations c JOIN friendships f ON f.user_low_id=c.direct_user_low_id " +
      "AND f.user_high_id=c.direct_user_high_id AND f.friendship_status='ACCEPTED' " +
      "JOIN conversation_members a ON a.conversation_id=c.id AND a.user_id=$2 AND a.member_status='ACTIVE' " +
      "JOIN conversation_members b ON b.conversation_id=c.id AND b.user_id=$3 AND b.member_status='ACTIVE' " +
      "JOIN devices d1 ON d1.id=$4 AND d1.user_id=a.user_id AND d1.device_status='ACTIVE' " +
      "JOIN devices d2 ON d2.id=$5 AND d2.user_id=b.user_id AND d2.device_status='ACTIVE' " +
      "WHERE c.id=$1 AND c.conversation_type='DIRECT' AND c.conversation_status='ACTIVE'",
      [call.conversation_id, call.caller_user_id, call.callee_user_id, call.caller_device_id, call.callee_device_id],
    );
    return Boolean(result.rowCount);
  }

  private expire(client: ChatSql, row: CallRow): Promise<CallRow> {
    const lastActivity = new Date(Math.min(row.expires_at.getTime(), row.last_seen_at.getTime()));
    return this.finish(client, row, row.state === "RINGING" ? "MISSED" : "FAILED", false, lastActivity);
  }

  private async finish(client: ChatSql, row: CallRow, outcome: CallOutcome,
      reportedConnected = false, lastActivity?: Date): Promise<CallRow> {
    // The caller and callee race on the same locked call row.
    const connected = row.state === "ACTIVE" && (row.connected_at !== null || reportedConnected);
    const result = connected ? "COMPLETED" : outcome;
    const historyId = await this.recordHistory(client, row, result, row.connected_at, lastActivity);
    const { rows: [finished] } = await client.query<CallRow>(
      "UPDATE direct_calls SET state=$2,offer=NULL,answer=NULL,expires_at=now() WHERE id=$1 RETURNING " + CALL_FIELDS,
      [row.id, result === "DECLINED" ? "DECLINED" : "ENDED"],
    );
    return { ...finished, history_id: historyId };
  }

  private async recordHistory(
    client: ChatSql,
    row: Pick<CallRow, "id" | "conversation_id" | "caller_device_id" | "media_kind">,
    outcome: CallOutcome,
    connectedAt?: Date | null,
    lastActivity?: Date,
  ): Promise<string> {
    // Use the same sequence allocator as the encrypted chat timeline.
    const { rows: [slot] } = await client.query<{ sequence_number: string; created_at: Date }>(
      "UPDATE conversations SET next_sequence=next_sequence+1,updated_at=GREATEST(updated_at,clock_timestamp()) " +
      "WHERE id=$1 RETURNING next_sequence-1 AS sequence_number, updated_at AS created_at", [row.conversation_id],
    );
    let duration: number | null = null;
    if (outcome === "COMPLETED") {
      const end = lastActivity ?? slot.created_at;
      duration = connectedAt ? Math.max(0, Math.floor((end.getTime() - connectedAt.getTime()) / 1000)) : 0;
    }
    const historyId = randomUUID();
    await client.query(
      "INSERT INTO direct_call_history(id,call_id,conversation_id,sender_device_id,sequence_number," +
      "media_kind,outcome,duration_seconds,created_at) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)",
      [historyId, row.id, row.conversation_id, row.caller_device_id, slot.sequence_number,
        row.media_kind, outcome, duration, slot.created_at],
    );
    return historyId;
  }

  async expirePendingCalls(): Promise<void> {
    if (this.sweeping) return;
    this.sweeping = true;
    const expired = "state IN ('RINGING','ACTIVE') AND NOT (" + LIVE + ")";
    try {
      const { rows } = await this.db.query<{ id: string }>(
        "SELECT id FROM direct_calls WHERE " + expired + " ORDER BY expires_at LIMIT 100",
      );
      for (const { id } of rows) {
        const finished = await this.db.tx(async (client) => {
          const { rows: [row] } = await client.query<CallRow>(
            "SELECT " + CALL_FIELDS + " FROM direct_calls WHERE id=$1 AND " + expired + " FOR UPDATE SKIP LOCKED", [id],
          );
          return row ? this.expire(client, row) : null;
        });
        if (finished) this.notifyFinished(finished);
      }
      await this.db.query("DELETE FROM direct_calls WHERE state IN ('DECLINED','ENDED') AND expires_at<now()-interval '5 minutes'");
    } catch {
      this.logger.warn("Could not finalize expired calls.");
    } finally {
      this.sweeping = false;
    }
  }

  private snapshot(row: CallRow) {
    const expired = row.history_outcome === "MISSED" || (!row.live && (row.state === "RINGING" || row.state === "ACTIVE"));
    const state = expired ? "EXPIRED" : row.state;
    return {
      id: row.id, conversationId: row.conversation_id, keyId: row.key_id,
      callerUserId: row.caller_user_id, calleeUserId: row.callee_user_id,
      callerDeviceId: row.caller_device_id, calleeDeviceId: row.callee_device_id,
      callerName: row.caller_name, mediaKind: row.media_kind, state,
      expiresAtEpochMillis: row.expires_at.getTime(),
      ...(row.history_outcome === "BUSY" ? { endReason: "RECIPIENT_BUSY" } : {}),
      offer: row.live ? row.offer?.toString("base64url") : undefined,
      answer: row.live ? row.answer?.toString("base64url") : undefined,
    };
  }

  private notify(row: CallRow): void {
    this.realtime.publishDirectCall(row.conversation_id, row.id, [row.caller_user_id, row.callee_user_id],
      [row.caller_device_id, row.callee_device_id]);
  }

  private notifyFinished(row: CallRow): void {
    this.notify(row);
    this.notifyHistory(row);
    this.pushCall(row, "call.finished");
  }

  private pushCall(row: CallRow, event: "call.incoming" | "call.finished"): void {
    const expiresAt = event === "call.incoming" ? row.expires_at : new Date(Date.now() + 45_000);
    void this.pushNotifications.sendDirectCall({
      event, callId: row.id, userId: row.callee_user_id, deviceId: row.callee_device_id, expiresAt,
    }).catch(() => this.logger.warn(`Could not send ${event} notification for call ${row.id}.`));
  }

  private notifyHistory(row: CallRow): void {
    if (row.history_id) this.realtime.publishMessage(row.history_id, row.conversation_id, [row.caller_user_id, row.callee_user_id]);
  }

  private iceUrls(value: string | undefined, scheme: RegExp): string[] {
    return (value ?? "").split(",").map((item) => item.trim()).filter((item) => scheme.test(item)).slice(0, 8);
  }
}

@Controller("v1/calls")
@UseGuards(AuthGuard)
export class DirectCallController {
  constructor(private readonly calls: DirectCallService) {}

  @Get("ice")
  ice(@Req() request: Request) {
    return this.calls.iceConfiguration(requestActor(request));
  }

  @Get("incoming")
  incoming(@Req() request: Request) {
    return this.calls.incoming(requestActor(request));
  }

  @Post()
  start(@Req() request: Request, @Body() body: StartDirectCallDto) {
    return this.calls.start(requestActor(request), body);
  }

  @Post("cancel")
  @HttpCode(HttpStatus.NO_CONTENT)
  cancel(@Req() request: Request, @Body() body: DirectCallAttemptDto) {
    return this.calls.cancelBeforeRinging(requestActor(request), body);
  }

  @Post(":callId/refresh")
  @HttpCode(HttpStatus.OK)
  refresh(@Req() request: Request, @Param("callId", new ParseUUIDPipe({ version: "4" })) id: string,
      @Body() body: CallConnectionDto) {
    return this.calls.refresh(requestActor(request), id.toLowerCase(), body);
  }

  @Post(":callId/answer")
  @HttpCode(HttpStatus.OK)
  answer(@Req() request: Request, @Param("callId", new ParseUUIDPipe({ version: "4" })) id: string,
      @Body() body: AnswerDirectCallDto) {
    return this.calls.answer(requestActor(request), id.toLowerCase(), body);
  }

  @Post(":callId/end")
  @HttpCode(HttpStatus.NO_CONTENT)
  end(@Req() request: Request, @Param("callId", new ParseUUIDPipe({ version: "4" })) id: string,
      @Body() body: EndDirectCallDto) {
    return this.calls.end(requestActor(request), id.toLowerCase(), body);
  }
}
