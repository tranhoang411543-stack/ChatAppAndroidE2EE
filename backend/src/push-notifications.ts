import {
  Body,
  Controller,
  Delete,
  Get,
  HttpCode,
  HttpStatus,
  Injectable,
  Logger,
  OnModuleDestroy,
  OnModuleInit,
  Param,
  Post,
  ParseUUIDPipe,
  Query,
  Req,
  UseGuards,
} from "@nestjs/common";
import { IsIn, IsString, MaxLength, MinLength } from "class-validator";
import { createSign, randomUUID } from "node:crypto";
import { Request } from "express";
import { PoolClient } from "pg";
import { AuthGuard } from "./auth.service";
import { AuthenticatedActor, badRequest, notFound, requestActor, unauthorized } from "./common";
import { DatabaseService } from "./database";

export class RegisterPushTokenDto {
  @IsString()
  @MinLength(32)
  @MaxLength(2048)
  token!: string;
}

export interface NewMessagePushEvent {
  messageId: string;
  conversationId: string;
  sequenceNumber: number;
  recipientUserIds: string[];
  conversationType: string;
  conversationTitle: string | null;
  groupAvatarId?: string | null;
  senderUserId: string;
  senderName: string;
  packetKind: string;
}

interface PushOutboxRow {
  id: string;
  device_id: string;
  user_id: string;
  payload: NewMessagePushEvent;
  attempts: number;
}

interface FcmSendResult {
  kind: "accepted" | "retry" | "failed";
  errorCode?: string;
  httpStatus?: number;
}

interface DirectCallPush {
  event: "call.incoming" | "call.finished";
  callId: string;
  userId: string;
  deviceId: string;
  expiresAt: Date;
}

const DEVICE_DELIVERY_FAILURE_CODES = [
  "MESSAGE_UNAVAILABLE",
  "ENVELOPE_UNAVAILABLE",
  "KEY_UNAVAILABLE",
  "DECRYPTION_FAILED",
  "DEVICE_IDENTITY_MISMATCH",
  "NOTIFICATIONS_DISABLED",
  "NOTIFICATION_FAILED",
  "SESSION_INVALID",
] as const;

export class PushDeliveryFailureDto {
  @IsString()
  @IsIn(DEVICE_DELIVERY_FAILURE_CODES)
  code!: typeof DEVICE_DELIVERY_FAILURE_CODES[number];
}

@Injectable()
export class PushNotificationService implements OnModuleInit, OnModuleDestroy {
  private readonly logger = new Logger(PushNotificationService.name);
  private readonly projectId = process.env.CHATAPP_FCM_PROJECT_ID?.trim() || "";
  private readonly clientEmail = process.env.CHATAPP_FCM_CLIENT_EMAIL?.trim() || "";
  private readonly privateKey = (process.env.CHATAPP_FCM_PRIVATE_KEY || "").replace(/\\n/g, "\n");
  private accessToken: string | undefined;
  private accessTokenExpiresAt = 0;
  private dispatchTimer: NodeJS.Timeout | undefined;
  private dispatching = false;

  constructor(private readonly db: DatabaseService) {
    const configValues = [this.projectId, this.clientEmail, this.privateKey];
    const supplied = configValues.filter((value) => value.length > 0).length;
    if (supplied === configValues.length) {
      if (!this.clientEmail.includes("@") || !this.privateKey.includes("PRIVATE KEY")) {
        throw new Error("The FCM service-account configuration is invalid.");
      }
      try {
        const signer = createSign("RSA-SHA256");
        signer.update("chatapp-fcm-config-check");
        signer.sign(this.privateKey);
      } catch {
        throw new Error("CHATAPP_FCM_PRIVATE_KEY is not a valid service-account private key.");
      }
      this.logger.log("Firebase Cloud Messaging push delivery is enabled.");
    } else {
      const reason = supplied > 0
        ? "because service-account configuration is incomplete"
        : "until configured";
      this.logger.warn(`Firebase Cloud Messaging push delivery is disabled ${reason}.`);
    }
  }

  onModuleInit(): void {
    if (!this.isConfigured()) return;
    this.dispatchTimer = setInterval(() => void this.dispatchPending(), 5000);
    this.dispatchTimer.unref();
    void this.replayRecoverableDeliveries()
      .then(() => this.dispatchPending())
      .catch(() => this.logger.warn("Recoverable push deliveries could not be requeued during startup."));
  }

  onModuleDestroy(): void {
    if (this.dispatchTimer) clearInterval(this.dispatchTimer);
  }

  /** Best-effort delivery after the call transaction commits, bounded by the invitation lifetime. */
  async sendDirectCall(event: DirectCallPush): Promise<void> {
    if (!this.isConfigured() || event.expiresAt.getTime() <= Date.now()) return;
    const incoming = event.event === "call.incoming";
    const { rows: [recipient] } = await this.db.query<{ registration_token: string }>(
      "SELECT p.registration_token FROM device_push_tokens p " +
      "JOIN devices d ON d.id=p.device_id AND d.user_id=p.user_id " +
      "WHERE p.device_id=$1 AND p.user_id=$2 AND d.device_status='ACTIVE' AND EXISTS (" +
      "SELECT 1 FROM auth_sessions s WHERE s.user_id=p.user_id AND s.device_id=p.device_id " +
      "AND s.revoked_at IS NULL AND s.refresh_expires_at>now()) AND (NOT $3::boolean OR EXISTS (" +
      "SELECT 1 FROM direct_calls c WHERE c.id=$4 AND c.callee_device_id=p.device_id " +
      "AND c.state='RINGING' AND c.expires_at>now()))",
      [event.deviceId, event.userId, incoming, event.callId],
    );
    if (!recipient) return;
    const accessToken = await this.getAccessToken();
    const lifetimeSeconds = Math.floor((event.expiresAt.getTime() - Date.now()) / 1000);
    if (lifetimeSeconds <= 0) return;
    const result = await this.sendToToken(accessToken, event.deviceId, recipient.registration_token, {
      event: event.event,
      callId: event.callId,
      expiresAtEpochMillis: String(event.expiresAt.getTime()),
    }, { priority: incoming ? "HIGH" : "NORMAL", ttl: lifetimeSeconds + "s" });
    if (result.kind !== "accepted" && result.errorCode !== "TOKEN_UNREGISTERED") {
      this.logger.warn(`FCM could not deliver ${event.event} for call ${event.callId} (${result.errorCode ?? "FCM_REJECTED"}).`);
    }
  }

  /** Adds one durable delivery per currently registered recipient device inside the message transaction. */
  async enqueueNewMessage(client: PoolClient, event: NewMessagePushEvent): Promise<void> {
    if (event.packetKind === "SYSTEM" || event.recipientUserIds.length === 0) return;
    await client.query(
      "INSERT INTO push_notification_outbox (message_id, device_id, user_id, payload) " +
      "SELECT $1, p.device_id, p.user_id, $2::jsonb FROM device_push_tokens p " +
      "JOIN devices d ON d.id = p.device_id AND d.user_id = p.user_id " +
      "JOIN conversation_members m ON m.conversation_id = $4 AND m.user_id = p.user_id " +
      "AND m.member_status = 'ACTIVE' AND NOT m.notifications_muted " +
      "AND $5 > COALESCE(m.cleared_through_sequence, 0) " +
      "WHERE p.user_id = ANY($3::uuid[]) AND d.device_status = 'ACTIVE' AND EXISTS (" +
      "SELECT 1 FROM auth_sessions s WHERE s.user_id = p.user_id AND s.device_id = p.device_id " +
      "AND s.revoked_at IS NULL AND s.refresh_expires_at > now()) " +
      "ON CONFLICT (message_id, device_id) DO NOTHING",
      [event.messageId, JSON.stringify(event), event.recipientUserIds, event.conversationId, event.sequenceNumber],
    );
  }

  async registerToken(actor: AuthenticatedActor, token: string): Promise<void> {
    const registrationToken = token.trim();
    if (registrationToken.length < 32 || registrationToken.length > 2048) {
      throw badRequest("PUSH_TOKEN_INVALID", "Push token is invalid.");
    }
    await this.db.tx(async (client) => {
      const device = await client.query(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'ACTIVE' FOR UPDATE",
        [actor.deviceId, actor.userId],
      );
      if (!device.rowCount) throw unauthorized();
      await client.query(
        "DELETE FROM device_push_tokens WHERE registration_token = $1 AND device_id <> $2",
        [registrationToken, actor.deviceId],
      );
      await client.query(
        "INSERT INTO device_push_tokens (device_id, user_id, registration_token, updated_at) " +
        "VALUES ($1, $2, $3, now()) ON CONFLICT (device_id) DO UPDATE SET " +
        "user_id = EXCLUDED.user_id, registration_token = EXCLUDED.registration_token, updated_at = now()",
        [actor.deviceId, actor.userId, registrationToken],
      );
      await client.query(
        "UPDATE push_notification_outbox SET delivery_status = 'PENDING', attempts = 0, available_at = now(), " +
        "provider_error_code = NULL, provider_http_status = NULL, delivery_failed_at = NULL, replay_count = replay_count + 1 " +
        "WHERE device_id = $1 AND user_id = $2 AND delivery_status = 'DELIVERY_FAILED' " +
        "AND replay_count < 1 AND provider_error_code IN " +
        "('FCM_CONFIGURATION', 'FCM_OAUTH_ERROR', 'FCM_NETWORK_ERROR', 'FCM_TIMEOUT', " +
        "'FCM_RATE_LIMITED', 'FCM_PROVIDER_ERROR', 'QUEUE_ERROR', 'QUEUE_TIMEOUT', " +
        "'TOKEN_UNAVAILABLE', 'TOKEN_UNREGISTERED', 'RETRY_EXHAUSTED') " +
        "AND delivery_failed_at > now() - interval '90 days'",
        [actor.deviceId, actor.userId],
      );
    });
  }

  async removeCurrentToken(actor: AuthenticatedActor): Promise<void> {
    await this.db.query(
      "DELETE FROM device_push_tokens WHERE user_id = $1 AND device_id = $2",
      [actor.userId, actor.deviceId],
    );
  }

  async pendingDeliveries(
    actor: AuthenticatedActor,
    limit: number,
    afterConversationId: string | undefined,
    afterSequenceNumber: number | undefined,
  ): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<{ payload: NewMessagePushEvent }>(
      "SELECT payload - 'recipientUserIds' AS payload FROM push_notification_outbox " +
      "WHERE user_id = $1 AND device_id = $2 " +
      "AND delivery_status IN ('FCM_ACCEPTED', 'DEVICE_FAILED') " +
      "AND ($3::text IS NULL OR (payload->>'conversationId', (payload->>'sequenceNumber')::bigint) " +
      "> ($3::text, $4::bigint)) " +
      "ORDER BY payload->>'conversationId', (payload->>'sequenceNumber')::bigint, created_at " +
      "LIMIT $5",
      [actor.userId, actor.deviceId, afterConversationId ?? null, afterSequenceNumber ?? null, limit],
    );
    return result.rows.map(({ payload }) => ({
      event: "chat.message",
      conversationId: payload.conversationId,
      messageId: payload.messageId,
      sequenceNumber: String(payload.sequenceNumber),
      conversationType: payload.conversationType,
      title: payload.conversationType === "GROUP" ? (payload.conversationTitle || "Nhóm chat") : payload.senderName,
      groupAvatarId: payload.conversationType === "GROUP" ? (payload.groupAvatarId || "monstera_leaf") : "",
      senderUserId: payload.senderUserId,
      senderName: payload.senderName,
      packetKind: payload.packetKind,
    }));
  }

  async acknowledgeDelivery(actor: AuthenticatedActor, messageId: string): Promise<void> {
    const result = await this.db.query(
      "UPDATE push_notification_outbox SET delivery_status = 'DEVICE_PROCESSED', " +
      "processed_at = COALESCE(processed_at, now()), device_failure_code = NULL, device_failed_at = NULL, " +
      "lease_token = NULL, leased_until = NULL " +
      "WHERE message_id = $1 AND user_id = $2 AND device_id = $3 " +
      "AND delivery_status <> 'DEVICE_PROCESSED' RETURNING id",
      [messageId, actor.userId, actor.deviceId],
    );
    if (!result.rowCount) {
      const existing = await this.db.query(
        "SELECT 1 FROM push_notification_outbox WHERE message_id = $1 AND user_id = $2 " +
        "AND device_id = $3 AND delivery_status = 'DEVICE_PROCESSED'",
        [messageId, actor.userId, actor.deviceId],
      );
      if (!existing.rowCount) throw notFound("PUSH_DELIVERY_NOT_FOUND");
    }
  }

  async recordDeviceFailure(actor: AuthenticatedActor, messageId: string, code: string): Promise<void> {
    const result = await this.db.query(
      "UPDATE push_notification_outbox SET delivery_status = 'DEVICE_FAILED', " +
      "device_failure_code = $4, device_failed_at = now(), lease_token = NULL, leased_until = NULL " +
      "WHERE message_id = $1 AND user_id = $2 AND device_id = $3 " +
      "AND delivery_status <> 'DEVICE_PROCESSED' RETURNING id",
      [messageId, actor.userId, actor.deviceId, code],
    );
    if (!result.rowCount) {
      const existing = await this.db.query(
        "SELECT 1 FROM push_notification_outbox WHERE message_id = $1 AND user_id = $2 " +
        "AND device_id = $3 AND delivery_status IN ('DEVICE_PROCESSED', 'DEVICE_FAILED')",
        [messageId, actor.userId, actor.deviceId],
      );
      if (!existing.rowCount) throw notFound("PUSH_DELIVERY_NOT_FOUND");
    }
  }

  private async dispatchPending(): Promise<void> {
    if (this.dispatching || !this.isConfigured()) return;
    this.dispatching = true;
    try {
      await this.db.query(
        "UPDATE push_notification_outbox SET delivery_status = 'DELIVERY_FAILED', " +
        "provider_error_code = 'RETRY_EXHAUSTED', delivery_failed_at = now(), " +
        "lease_token = NULL, leased_until = NULL " +
        "WHERE delivery_status = 'PENDING' AND attempts >= 12 " +
        "AND (leased_until IS NULL OR leased_until < now())",
      );
      const leaseToken = randomUUID();
      const claimed = await this.db.query<PushOutboxRow>(
        "WITH due AS (SELECT id FROM push_notification_outbox WHERE delivery_status = 'PENDING' " +
        "AND attempts < 12 AND available_at <= now() " +
        "AND (leased_until IS NULL OR leased_until < now()) ORDER BY created_at LIMIT 20 " +
        "FOR UPDATE SKIP LOCKED) " +
        "UPDATE push_notification_outbox AS outbox SET lease_token = $1::uuid, " +
        "leased_until = now() + interval '60 seconds', attempts = attempts + 1 " +
        "FROM due WHERE outbox.id = due.id " +
        "RETURNING outbox.id, outbox.device_id, outbox.user_id, outbox.payload, outbox.attempts",
        [leaseToken],
      );
      if (claimed.rows.length === 0) return;
      let accessToken: string;
      try {
        accessToken = await this.getAccessToken();
      } catch (error) {
        await Promise.all(claimed.rows.map((row) => this.retryOutboxRow(row, leaseToken, "FCM_OAUTH_ERROR")));
        return;
      }
      await Promise.all(claimed.rows.map((row) => this.deliverOutboxRow(row, leaseToken, accessToken)));
    } catch (error) {
      const reason = error instanceof Error && error.name === "TimeoutError" ? "QUEUE_TIMEOUT" : "QUEUE_ERROR";
      this.logger.warn("Push notification queue processing was deferred (" + reason + ").");
    } finally {
      this.dispatching = false;
    }
  }

  private async replayRecoverableDeliveries(): Promise<void> {
    const result = await this.db.query(
      "UPDATE push_notification_outbox SET delivery_status = 'PENDING', attempts = 0, available_at = now(), " +
      "provider_error_code = NULL, provider_http_status = NULL, delivery_failed_at = NULL, replay_count = replay_count + 1 " +
      "WHERE delivery_status = 'DELIVERY_FAILED' AND replay_count < 1 " +
      "AND provider_error_code IN ('FCM_CONFIGURATION', 'FCM_OAUTH_ERROR', 'FCM_NETWORK_ERROR', 'FCM_TIMEOUT', " +
      "'FCM_RATE_LIMITED', 'FCM_PROVIDER_ERROR', 'QUEUE_ERROR', 'QUEUE_TIMEOUT', 'RETRY_EXHAUSTED') " +
      "AND delivery_failed_at > now() - interval '90 days'",
    );
    if (result.rowCount) this.logger.log("Requeued " + result.rowCount + " recoverable push delivery record(s).");
  }

  private async deliverOutboxRow(row: PushOutboxRow, leaseToken: string, accessToken: string): Promise<void> {
    try {
      const tokenResult = await this.db.query<{ registration_token: string }>(
        "SELECT p.registration_token FROM device_push_tokens p " +
        "JOIN devices d ON d.id = p.device_id AND d.user_id = p.user_id " +
        "WHERE p.device_id = $1 AND p.user_id = $2 AND d.device_status = 'ACTIVE' AND EXISTS (" +
        "SELECT 1 FROM auth_sessions s WHERE s.user_id = p.user_id AND s.device_id = p.device_id " +
        "AND s.revoked_at IS NULL AND s.refresh_expires_at > now()) AND EXISTS (" +
        "SELECT 1 FROM conversation_members m WHERE m.conversation_id=$3 AND m.user_id=p.user_id AND m.member_status='ACTIVE' " +
        "AND NOT m.notifications_muted AND $4 > COALESCE(m.cleared_through_sequence, 0)) " +
        "AND EXISTS (SELECT 1 FROM push_notification_outbox o WHERE o.id=$5 AND o.lease_token=$6 " +
        "AND o.delivery_status='PENDING')",
        [row.device_id, row.user_id, row.payload.conversationId, row.payload.sequenceNumber, row.id, leaseToken],
      );
      if (!tokenResult.rows[0]) {
        await this.failOutboxRow(row.id, leaseToken, "TOKEN_UNAVAILABLE");
        return;
      }
      const result = await this.sendMessageToToken(accessToken, row.device_id,
        tokenResult.rows[0].registration_token, row.payload);
      if (result.kind === "accepted") {
        await this.markFcmAccepted(row.id, leaseToken);
        return;
      }
      if (result.kind === "failed") {
        await this.failOutboxRow(row.id, leaseToken, result.errorCode || "FCM_REJECTED", result.httpStatus);
        return;
      }
      await this.retryOutboxRow(row, leaseToken, result.errorCode || "FCM_TEMPORARY_ERROR", result.httpStatus);
    } catch (error) {
      const reason = error instanceof Error && error.name === "TimeoutError" ? "FCM_TIMEOUT" : "FCM_NETWORK_ERROR";
      await this.retryOutboxRow(row, leaseToken, reason);
    }
  }

  private async markFcmAccepted(id: string, leaseToken: string): Promise<void> {
    await this.db.query(
      "UPDATE push_notification_outbox SET delivery_status = 'FCM_ACCEPTED', fcm_accepted_at = now(), " +
      "provider_error_code = NULL, provider_http_status = NULL, lease_token = NULL, leased_until = NULL " +
      "WHERE id = $1 AND lease_token = $2 AND delivery_status = 'PENDING'",
      [id, leaseToken],
    );
  }

  private async failOutboxRow(
    id: string,
    leaseToken: string,
    errorCode: string,
    httpStatus?: number,
  ): Promise<void> {
    this.logger.warn("Push delivery failed permanently (code=" + errorCode +
      (httpStatus === undefined ? ")." : ", http=" + httpStatus + ")."));
    await this.db.query(
      "UPDATE push_notification_outbox SET delivery_status = 'DELIVERY_FAILED', " +
      "provider_error_code = $1, provider_http_status = $2, delivery_failed_at = now(), " +
      "lease_token = NULL, leased_until = NULL WHERE id = $3 AND lease_token = $4",
      [errorCode, httpStatus ?? null, id, leaseToken],
    );
  }

  private async retryOutboxRow(
    row: PushOutboxRow,
    leaseToken: string,
    errorCode: string,
    httpStatus?: number,
  ): Promise<void> {
    if (row.attempts >= 12) {
      this.logger.warn("Push delivery retry limit reached (code=" + errorCode +
        (httpStatus === undefined ? ")." : ", http=" + httpStatus + ")."));
      await this.db.query(
        "UPDATE push_notification_outbox SET delivery_status = 'DELIVERY_FAILED', " +
        "provider_error_code = $1, provider_http_status = $2, delivery_failed_at = now(), " +
        "lease_token = NULL, leased_until = NULL WHERE id = $3 AND lease_token = $4",
        [errorCode, httpStatus ?? null, row.id, leaseToken],
      );
      return;
    }
    const baseDelaySeconds = Math.min(3600, 5 * (2 ** Math.min(row.attempts, 10)));
    const delaySeconds = Math.max(5, Math.round(baseDelaySeconds * (0.8 + Math.random() * 0.4)));
    await this.db.query(
      "UPDATE push_notification_outbox SET available_at = now() + ($1::text || ' seconds')::interval, " +
      "provider_error_code = $2, provider_http_status = $3, lease_token = NULL, leased_until = NULL " +
      "WHERE id = $4 AND lease_token = $5",
      [delaySeconds, errorCode, httpStatus ?? null, row.id, leaseToken],
    );
  }

  private isConfigured(): boolean {
    return this.projectId.length > 0 && this.clientEmail.length > 0 && this.privateKey.length > 0;
  }

  private sendMessageToToken(
    accessToken: string,
    deviceId: string,
    registrationToken: string,
    event: NewMessagePushEvent,
  ): Promise<FcmSendResult> {
    const isGroup = event.conversationType === "GROUP";
    const data = {
      event: "chat.message",
      conversationId: event.conversationId,
      messageId: event.messageId,
      sequenceNumber: String(event.sequenceNumber),
      conversationType: isGroup ? "GROUP" : "DIRECT",
      title: isGroup ? (event.conversationTitle || "Nhóm chat") : event.senderName,
      groupAvatarId: isGroup ? (event.groupAvatarId || "monstera_leaf") : "",
      senderUserId: event.senderUserId,
      senderName: event.senderName,
      packetKind: event.packetKind,
    };
    return this.sendToToken(accessToken, deviceId, registrationToken, data, { priority: "HIGH", ttl: "2419200s" });
  }

  private async sendToToken(
    accessToken: string,
    deviceId: string,
    registrationToken: string,
    data: Record<string, string>,
    android: { priority: "HIGH" | "NORMAL"; ttl: string },
  ): Promise<FcmSendResult> {
    const response = await fetch(
      "https://fcm.googleapis.com/v1/projects/" + encodeURIComponent(this.projectId) + "/messages:send",
      {
        method: "POST",
        headers: {
          authorization: "Bearer " + accessToken,
          "content-type": "application/json; charset=utf-8",
        },
        body: JSON.stringify({
          message: {
            token: registrationToken,
            data,
            android,
          },
        }),
        signal: AbortSignal.timeout(7000),
      },
    );
    if (response.ok) return { kind: "accepted" };
    let errorBody: unknown;
    try {
      errorBody = await response.json();
    } catch {
      errorBody = undefined;
    }
    const errorCode = this.fcmErrorCode(errorBody);
    if (errorCode === "UNREGISTERED") {
      await this.db.query(
        "DELETE FROM device_push_tokens WHERE device_id = $1 AND registration_token = $2",
        [deviceId, registrationToken],
      );
      return { kind: "failed", errorCode: "TOKEN_UNREGISTERED", httpStatus: response.status };
    }
    if (response.status === 400 || errorCode === "INVALID_ARGUMENT") {
      return { kind: "failed", errorCode: "FCM_INVALID_PAYLOAD", httpStatus: response.status };
    }
    if (response.status === 401 || response.status === 403) {
      return { kind: "retry", errorCode: "FCM_CONFIGURATION", httpStatus: response.status };
    }
    if (response.status === 429 || response.status >= 500) {
      return { kind: "retry", errorCode: response.status === 429 ? "FCM_RATE_LIMITED" : "FCM_PROVIDER_ERROR",
        httpStatus: response.status };
    }
    return { kind: "failed", errorCode: "FCM_REJECTED", httpStatus: response.status };
  }

  private async getAccessToken(): Promise<string> {
    const nowSeconds = Math.floor(Date.now() / 1000);
    if (this.accessToken && this.accessTokenExpiresAt > nowSeconds + 60) return this.accessToken;
    const header = this.base64Url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
    const claims = this.base64Url(JSON.stringify({
      iss: this.clientEmail,
      scope: "https://www.googleapis.com/auth/firebase.messaging",
      aud: "https://oauth2.googleapis.com/token",
      iat: nowSeconds,
      exp: nowSeconds + 3600,
    }));
    const unsigned = header + "." + claims;
    const signer = createSign("RSA-SHA256");
    signer.update(unsigned);
    const assertion = unsigned + "." + signer.sign(this.privateKey, "base64url");
    const response = await fetch("https://oauth2.googleapis.com/token", {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
        assertion,
      }),
      signal: AbortSignal.timeout(7000),
    });
    if (!response.ok) throw new Error("FCM OAuth token request failed.");
    const value = await response.json() as { access_token?: unknown; expires_in?: unknown };
    if (typeof value.access_token !== "string" || typeof value.expires_in !== "number") {
      throw new Error("FCM OAuth token response is invalid.");
    }
    this.accessToken = value.access_token;
    this.accessTokenExpiresAt = nowSeconds + value.expires_in;
    return value.access_token;
  }

  private fcmErrorCode(value: unknown): string | undefined {
    if (!value || typeof value !== "object") return undefined;
    const error = (value as { error?: { status?: unknown; details?: unknown } }).error;
    if (Array.isArray(error?.details)) {
      const fcmError = error.details.find((detail) => detail && typeof detail === "object"
        && typeof (detail as { errorCode?: unknown }).errorCode === "string");
      const code = fcmError && (fcmError as { errorCode: string }).errorCode;
      if (code) return code;
    }
    return typeof error?.status === "string" ? error.status : undefined;
  }

  private base64Url(value: string): string {
    return Buffer.from(value, "utf8").toString("base64url");
  }
}

@Controller("v1/me/push-token")
@UseGuards(AuthGuard)
export class PushNotificationController {
  constructor(private readonly pushNotifications: PushNotificationService) {}

  @Post()
  @HttpCode(HttpStatus.NO_CONTENT)
  register(@Req() request: Request, @Body() body: RegisterPushTokenDto): Promise<void> {
    return this.pushNotifications.registerToken(requestActor(request), body.token);
  }

  @Delete()
  @HttpCode(HttpStatus.NO_CONTENT)
  remove(@Req() request: Request): Promise<void> {
    return this.pushNotifications.removeCurrentToken(requestActor(request));
  }
}

@Controller("v1/me/push-deliveries")
@UseGuards(AuthGuard)
export class PushDeliveryController {
  constructor(private readonly pushNotifications: PushNotificationService) {}

  @Get("pending")
  pending(
    @Req() request: Request,
    @Query("limit") limitValue: string | undefined,
    @Query("afterConversationId") afterConversationId: string | undefined,
    @Query("afterSequenceNumber") afterSequenceValue: string | undefined,
  ): Promise<Array<Record<string, unknown>>> {
    let limit = 100;
    if (limitValue !== undefined) {
      if (!/^\d+$/.test(limitValue) || !Number.isSafeInteger(Number(limitValue)) ||
          Number(limitValue) < 1 || Number(limitValue) > 100) {
        throw badRequest("VALIDATION_FAILED", "The request is invalid.");
      }
      limit = Number(limitValue);
    }
    if ((afterConversationId === undefined) !== (afterSequenceValue === undefined) ||
        (afterConversationId !== undefined && !/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(afterConversationId)) ||
        (afterSequenceValue !== undefined && (!/^[1-9][0-9]*$/.test(afterSequenceValue) ||
          !Number.isSafeInteger(Number(afterSequenceValue))))) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    return this.pushNotifications.pendingDeliveries(
      requestActor(request), limit, afterConversationId?.toLowerCase(),
      afterSequenceValue === undefined ? undefined : Number(afterSequenceValue),
    );
  }

  @Post(":messageId/ack")
  @HttpCode(HttpStatus.NO_CONTENT)
  acknowledge(
    @Req() request: Request,
    @Param("messageId", new ParseUUIDPipe({ version: "4" })) messageId: string,
  ): Promise<void> {
    return this.pushNotifications.acknowledgeDelivery(requestActor(request), messageId.toLowerCase());
  }

  @Post(":messageId/failure")
  @HttpCode(HttpStatus.NO_CONTENT)
  failure(
    @Req() request: Request,
    @Param("messageId", new ParseUUIDPipe({ version: "4" })) messageId: string,
    @Body() body: PushDeliveryFailureDto,
  ): Promise<void> {
    return this.pushNotifications.recordDeviceFailure(requestActor(request), messageId.toLowerCase(), body.code);
  }
}
