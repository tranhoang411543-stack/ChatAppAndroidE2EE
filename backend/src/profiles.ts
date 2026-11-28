import {
  Body,
  Controller,
  Delete,
  Get,
  HttpCode,
  HttpStatus,
  Injectable,
  NotFoundException,
  Param,
  ParseUUIDPipe,
  Patch,
  Post,
  Put,
  Query,
  Req,
  Res,
  UseGuards,
} from "@nestjs/common";
import {
  ArrayMaxSize,
  IsArray,
  IsDateString,
  IsEnum,
  IsInt,
  IsOptional,
  IsString,
  IsUUID,
  ValidateNested,
  Length,
  MaxLength,
  Matches,
  Min,
  ValidateIf,
} from "class-validator";
import { Type } from "class-transformer";
import { Request, Response } from "express";
import { randomUUID } from "node:crypto";
import { DatabaseService, SqlClient } from "./database";
import {
  badRequest,
  conflict,
  constantTimeEqual,
  decodeBase64Url,
  decodeExact,
  DomainError,
  forbidden,
  notFound,
  requestActor,
  serviceUnavailable,
  sha256,
  tooManyRequests,
} from "./common";
import {
  hashVerificationCode,
  nextVerificationCode,
  normalizePhoneE164,
  verificationCodeMatches,
  isLocalProfile,
  AuthGuard,
  LocalDemoSmsInbox,
} from "./auth.service";
import { PhoneVerificationConfirmDto, PhoneVerificationRequestDto } from "./auth.dto";
import { AuthenticatedActor } from "./common";
import { RealtimeService } from "./realtime";

enum Gender {
  FEMALE = "FEMALE",
  MALE = "MALE",
  NON_BINARY = "NON_BINARY",
  PREFER_NOT_TO_SAY = "PREFER_NOT_TO_SAY",
}

export class ProfileUpdateDto {
  @ValidateIf((_object, value) => value !== undefined)
  @IsString()
  @Length(1, 80)
  displayName?: string;

  @IsOptional()
  @IsString()
  @MaxLength(280)
  bio?: string | null;

  @IsOptional()
  @IsDateString()
  birthDate?: string | null;

  @IsOptional()
  @IsEnum(Gender)
  gender?: Gender | null;
}

export class PhoneUpdateDto {
  @IsString()
  @Matches(/^[0-9]{10}$/)
  phone!: string;
}

export class DeviceSyncKeyEnvelopeDto {
  @IsUUID()
  conversationId!: string;

  @IsInt()
  @Min(1)
  membershipVersion!: number;

  @IsUUID()
  epochId!: string;

  @IsString()
  @Length(1, 2048)
  ephemeralPublicKey!: string;

  @IsString()
  @Length(1, 128)
  hkdfSalt!: string;

  @IsString()
  @Length(1, 128)
  nonce!: string;

  @IsString()
  @Length(1, 2048)
  encryptedContentKey!: string;
}

export class ApproveDeviceSyncDto {
  @IsArray()
  @ArrayMaxSize(500)
  @ValidateNested({ each: true })
  @Type(() => DeviceSyncKeyEnvelopeDto)
  conversationKeys!: DeviceSyncKeyEnvelopeDto[];
}

class DeviceSyncEnvelopeFieldsDto {
  @IsString()
  @Length(1, 2048)
  ephemeralPublicKey!: string;

  @IsString()
  @Length(1, 128)
  hkdfSalt!: string;

  @IsString()
  @Length(1, 128)
  nonce!: string;

  @IsString()
  @Length(1, 2048)
  encryptedContentKey!: string;
}

export class DeviceSyncMessageEnvelopeDto extends DeviceSyncEnvelopeFieldsDto {
  @IsUUID()
  messageId!: string;
}

export class DeviceSyncAttachmentEnvelopeDto extends DeviceSyncEnvelopeFieldsDto {
  @IsUUID()
  attachmentId!: string;
}

export class DeviceSyncLegacyEnvelopeBatchDto {
  @IsArray()
  @ArrayMaxSize(100)
  @ValidateNested({ each: true })
  @Type(() => DeviceSyncMessageEnvelopeDto)
  messageEnvelopes!: DeviceSyncMessageEnvelopeDto[];

  @IsArray()
  @ArrayMaxSize(100)
  @ValidateNested({ each: true })
  @Type(() => DeviceSyncAttachmentEnvelopeDto)
  attachmentEnvelopes!: DeviceSyncAttachmentEnvelopeDto[];
}

interface Row extends Record<string, unknown> {
  id?: string;
  user_id?: string;
  phone_e164?: string | null;
  email?: string;
  handle?: string;
  display_name?: string;
  account_status?: string;
  bio?: string | null;
  birth_date?: string | null;
  gender?: Gender | null;
  [key: string]: unknown;
}

interface UserSearchCriteria {
  escapedQuery: string;
  emailLookup: string | null;
  phoneLookup: string | null;
}

@Injectable()
export class ProfileService {
  constructor(
    private readonly db: DatabaseService,
    private readonly localSms: LocalDemoSmsInbox,
    private readonly realtime: RealtimeService,
  ) {}

  private userSearchCriteria(rawQuery: string | undefined): UserSearchCriteria {
    const query = (rawQuery || "").trim();
    if (query.length < 2) {
      throw badRequest("SEARCH_QUERY_TOO_SHORT", "Enter at least two characters to search.");
    }
    if (query.length > 254) {
      throw badRequest("SEARCH_QUERY_TOO_LONG", "The search query is too long.");
    }
    // Keep wildcard characters literal so search results and avatar authorization share semantics.
    const escapedQuery = query.replace(/[!%_]/g, "!$&");
    const emailLookup = query.includes("@") ? query.toLowerCase() : null;
    let phoneLookup: string | null = null;
    if (/^\+?[0-9\s().-]+$/.test(query)) {
      try {
        phoneLookup = normalizePhoneE164(query);
      } catch {
        // A query that is not a valid E.164 or supported Vietnamese number is not a phone lookup.
      }
    }
    return { escapedQuery, emailLookup, phoneLookup };
  }

  async current(actor: AuthenticatedActor): Promise<Record<string, unknown>> {
    const result = await this.db.query<Row>(
      "SELECT u.id, u.handle, u.display_name, u.email, u.account_status, u.phone_e164, u.bio, " +
      "u.birth_date::text AS birth_date, u.gender, a.updated_at AS avatar_updated_at, " +
      "p.phone_e164 AS pending_phone_e164 " +
      "FROM user_accounts u " +
      "LEFT JOIN profile_avatars a ON a.user_id = u.id " +
      "LEFT JOIN LATERAL (SELECT phone_e164 FROM phone_verification_codes c " +
      "WHERE c.user_id = u.id AND c.consumed_at IS NULL AND c.expires_at > now() " +
      "ORDER BY c.created_at DESC LIMIT 1) p ON true WHERE u.id = $1",
      [actor.userId],
    );
    const user = result.rows[0];
    if (!user) throw notFound("USER_NOT_FOUND");
    return {
      id: user.id,
      handle: user.handle,
      displayName: user.display_name,
      email: user.email,
      emailVerified: user.account_status === "ACTIVE",
      phoneE164: user.phone_e164,
      phoneVerified: user.phone_e164 !== null,
      pendingPhoneE164: user.pending_phone_e164,
      bio: user.bio,
      birthDate: user.birth_date,
      gender: user.gender,
      hasAvatar: user.avatar_updated_at !== null,
      avatarUpdatedAt: user.avatar_updated_at,
    };
  }

  async update(actor: AuthenticatedActor, request: ProfileUpdateDto): Promise<Record<string, unknown>> {
    const hasField = (field: keyof ProfileUpdateDto) => request[field] !== undefined;
    const assignments: string[] = [];
    const values: unknown[] = [];
    const setField = (column: string, value: unknown) => {
      values.push(value);
      assignments.push(`${column} = $${values.length}`);
    };

    if (hasField("displayName")) {
      const displayName = request.displayName?.trim();
      if (!displayName) throw badRequest("DISPLAY_NAME_REQUIRED", "Tên hiển thị không được để trống.");
      setField("display_name", displayName);
    }
    if (hasField("bio")) {
      setField("bio", this.normalizeBio(request.bio));
    }
    if (hasField("birthDate") && request.birthDate && request.birthDate >= new Date().toISOString().slice(0, 10)) {
      throw badRequest("BIRTH_DATE_INVALID", "Ngày sinh phải trước ngày hiện tại.");
    }
    if (hasField("birthDate")) {
      setField("birth_date", request.birthDate || null);
    }
    if (hasField("gender")) {
      setField("gender", request.gender || null);
    }
    if (assignments.length === 0) {
      throw badRequest("PROFILE_UPDATE_EMPTY", "Không có thông tin nào để cập nhật.");
    }

    assignments.push("updated_at = now()");
    values.push(actor.userId);
    await this.db.query(
      `UPDATE user_accounts SET ${assignments.join(", ")} WHERE id = $${values.length}`,
      values,
    );
    return this.current(actor);
  }

  async updatePhone(actor: AuthenticatedActor, request: PhoneUpdateDto): Promise<Record<string, unknown>> {
    const phoneE164 = request.phone.startsWith("0")
      ? normalizePhoneE164(request.phone)
      : normalizePhoneE164(`+84${request.phone}`);
    await this.db.tx(async (client) => {
      const userResult = await client.query<Row>(
        "SELECT phone_e164 FROM user_accounts WHERE id = $1 FOR UPDATE",
        [actor.userId],
      );
      if (!userResult.rows[0]) throw notFound("USER_NOT_FOUND");

      const existing = await client.query(
        "SELECT 1 FROM user_accounts WHERE phone_e164 = $1 AND id <> $2",
        [phoneE164, actor.userId],
      );
      if (existing.rowCount) {
        throw conflict("PHONE_ALREADY_REGISTERED", "Số điện thoại này đã được dùng cho một tài khoản khác.");
      }

      await client.query(
        "UPDATE user_accounts SET phone_e164 = $1, updated_at = now() WHERE id = $2",
        [phoneE164, actor.userId],
      );
      await client.query(
        "UPDATE phone_verification_codes SET consumed_at = now() WHERE user_id = $1 AND consumed_at IS NULL",
        [actor.userId],
      );
    });
    return this.current(actor);
  }

  private userSearchSql(): string {
    return (
      "SELECT u.id, u.handle, u.display_name, avatar.updated_at AS avatar_updated_at, " +
      "friendship.friendship_status, friendship.requested_by_user_id " +
      "FROM user_accounts u LEFT JOIN profile_avatars avatar ON avatar.user_id = u.id " +
      "LEFT JOIN friendships friendship ON friendship.user_low_id = LEAST($4::uuid, u.id) " +
      "AND friendship.user_high_id = GREATEST($4::uuid, u.id) " +
      "WHERE u.account_status = 'ACTIVE' " +
      "AND COALESCE(friendship.friendship_status, '') <> 'BLOCKED' " +
      "AND (u.display_name ILIKE '%' || $1 || '%' ESCAPE '!' " +
      "OR u.handle ILIKE '%' || $1 || '%' ESCAPE '!' " +
      "OR ($2::text IS NOT NULL AND lower(u.email) = $2) " +
      "OR ($3::text IS NOT NULL AND u.phone_e164 = $3)) " +
      "ORDER BY u.handle ASC LIMIT 20"
    );
  }

  private searchRelationship(user: Row, actor: AuthenticatedActor): string {
    if (user.friendship_status === "ACCEPTED") return "ACCEPTED";
    if (user.friendship_status === "PENDING") {
      return String(user.requested_by_user_id) === actor.userId ? "PENDING_OUTGOING" : "PENDING_INCOMING";
    }
    return "NONE";
  }

  private searchResult(user: Row, actor: AuthenticatedActor): Record<string, unknown> {
    const friendshipStatus = this.searchRelationship(user, actor);
    return {
      id: user.id,
      handle: user.handle,
      displayName: user.display_name,
      hasAvatar: user.avatar_updated_at !== null,
      avatarUpdatedAt: user.avatar_updated_at,
      friendRequestSent: friendshipStatus === "PENDING_OUTGOING",
      friendshipStatus,
    };
  }

  async search(actor: AuthenticatedActor, query: string | undefined): Promise<Array<Record<string, unknown>>> {
    const criteria = this.userSearchCriteria(query);
    const result = await this.db.query<Row>(this.userSearchSql(),
      [criteria.escapedQuery, criteria.emailLookup, criteria.phoneLookup, actor.userId]);
    return result.rows.map((user) => this.searchResult(user, actor));
  }

  async searchProfile(actor: AuthenticatedActor, userId: string, query: string | undefined): Promise<Record<string, unknown>> {
    const criteria = this.userSearchCriteria(query);
    // The detail is available only for one currently visible, non-blocked search result.
    const result = await this.db.query<Row>(
      "WITH searchable AS (" + this.userSearchSql() + ") " +
      "SELECT searchable.*, u.birth_date::text AS birth_date, u.gender FROM searchable " +
      "JOIN user_accounts u ON u.id = searchable.id " +
      "WHERE searchable.id = $5::uuid AND searchable.id <> $4::uuid",
      [criteria.escapedQuery, criteria.emailLookup, criteria.phoneLookup, actor.userId, userId],
    );
    const user = result.rows[0];
    if (!user) throw notFound("USER_NOT_FOUND");
    return { ...this.searchResult(user, actor), birthDate: user.birth_date, gender: user.gender };
  }

  async contactProfile(actor: AuthenticatedActor, userId: string): Promise<Record<string, unknown>> {
    const result = await this.db.query<Row>(
      "SELECT u.id, u.handle, u.display_name, u.birth_date::text AS birth_date, u.gender, " +
      "avatar.updated_at AS avatar_updated_at, friendship.friendship_status, friendship.requested_by_user_id " +
      "FROM user_accounts u " +
      "JOIN friendships friendship ON friendship.user_low_id = LEAST($1::uuid, u.id) " +
      "AND friendship.user_high_id = GREATEST($1::uuid, u.id) " +
      "AND friendship.friendship_status IN ('ACCEPTED', 'PENDING') " +
      "LEFT JOIN profile_avatars avatar ON avatar.user_id = u.id " +
      "WHERE u.id = $2::uuid AND u.id <> $1::uuid AND u.account_status = 'ACTIVE'",
      [actor.userId, userId],
    );
    const user = result.rows[0];
    if (!user) throw notFound("USER_NOT_FOUND");
    return { ...this.searchResult(user, actor), birthDate: user.birth_date, gender: user.gender };
  }

  async groupMemberProfile(actor: AuthenticatedActor, conversationId: string, userId: string): Promise<Record<string, unknown>> {
    const result = await this.db.query<Row>(
      "SELECT u.id, u.handle, u.display_name, u.birth_date::text AS birth_date, u.gender, " +
      "avatar.updated_at AS avatar_updated_at, friendship.friendship_status, friendship.requested_by_user_id " +
      "FROM conversations c " +
      "JOIN conversation_members viewer ON viewer.conversation_id = c.id " +
      "AND viewer.user_id = $1::uuid AND viewer.member_status = 'ACTIVE' " +
      "JOIN conversation_members peer ON peer.conversation_id = c.id AND peer.user_id = $2::uuid " +
      "JOIN user_accounts u ON u.id = peer.user_id AND u.account_status = 'ACTIVE' " +
      "LEFT JOIN profile_avatars avatar ON avatar.user_id = u.id " +
      "LEFT JOIN friendships friendship ON friendship.user_low_id = LEAST($1::uuid, u.id) " +
      "AND friendship.user_high_id = GREATEST($1::uuid, u.id) " +
      "WHERE c.id = $3::uuid AND c.conversation_type = 'GROUP' " +
      "AND c.conversation_status IN ('ACTIVE', 'CLOSED') " +
      "AND COALESCE(friendship.friendship_status, '') <> 'BLOCKED'",
      [actor.userId, userId, conversationId],
    );
    const user = result.rows[0];
    if (!user) throw notFound("USER_NOT_FOUND");
    return { ...this.searchResult(user, actor), birthDate: user.birth_date, gender: user.gender };
  }

  async publicProfile(userId: string): Promise<Record<string, unknown>> {
    const result = await this.db.query<Row>(
      "SELECT id, handle, display_name FROM user_accounts WHERE id = $1",
      [userId],
    );
    const user = result.rows[0];
    if (!user) throw notFound("USER_NOT_FOUND");
    return { id: user.id, handle: user.handle, displayName: user.display_name };
  }

  async requestPhoneVerification(
    actor: AuthenticatedActor,
    request: PhoneVerificationRequestDto,
  ): Promise<Record<string, unknown>> {
    if (!isLocalProfile()) {
      throw serviceUnavailable("SMS_DELIVERY_UNAVAILABLE", "Dịch vụ gửi SMS chưa được cấu hình.");
    }
    const phoneE164 = normalizePhoneE164(request.phone);
    const now = new Date();
    const rawCode = nextVerificationCode();
    const expiresAt = new Date(now.getTime() + this.positiveInteger("CHATAPP_PHONE_VERIFICATION_TTL_MINUTES", 10) * 60000);
    const alreadyVerified = await this.db.tx(async (client) => {
      const userResult = await client.query<Row>("SELECT phone_e164 FROM user_accounts WHERE id = $1 FOR UPDATE", [actor.userId]);
      const user = userResult.rows[0];
      if (!user) throw notFound("USER_NOT_FOUND");
      if (user.phone_e164 === phoneE164) return true;
      const used = await client.query("SELECT 1 FROM user_accounts WHERE phone_e164 = $1", [phoneE164]);
      if (used.rowCount) {
        throw conflict("PHONE_ALREADY_REGISTERED", "Số điện thoại này đã được dùng cho một tài khoản khác.");
      }
      const maxRequests = this.positiveInteger("CHATAPP_MAX_PHONE_VERIFICATION_REQUESTS_PER_HOUR", 5);
      const windowStart = new Date(now.getTime() - 60 * 60000);
      const userCount = await client.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM phone_verification_codes WHERE user_id = $1 AND created_at > $2",
        [actor.userId, windowStart],
      );
      const phoneCount = await client.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM phone_verification_codes WHERE phone_e164 = $1 AND created_at > $2",
        [phoneE164, windowStart],
      );
      if (Number(userCount.rows[0].count) >= maxRequests || Number(phoneCount.rows[0].count) >= maxRequests) {
        throw tooManyRequests("PHONE_VERIFICATION_RATE_LIMITED", "Bạn đã yêu cầu quá nhiều mã SMS. Hãy thử lại sau.");
      }
      await client.query(
        "UPDATE phone_verification_codes SET consumed_at = $1 WHERE user_id = $2 AND consumed_at IS NULL",
        [now, actor.userId],
      );
      await client.query(
        "INSERT INTO phone_verification_codes (id, user_id, phone_e164, code_hash, expires_at, created_at) " +
        "VALUES ($1, $2, $3, $4, $5, $6)",
        [randomUUID(), actor.userId, phoneE164, hashVerificationCode(rawCode), expiresAt, now],
      );
      return false;
    });
    if (!alreadyVerified) this.localSms.record(actor.userId, phoneE164, rawCode, expiresAt);
    return {
      phoneE164,
      expiresAt: alreadyVerified ? null : expiresAt.toISOString(),
      alreadyVerified,
    };
  }

  async confirmPhoneVerification(actor: AuthenticatedActor, request: PhoneVerificationConfirmDto): Promise<void> {
    const now = new Date();
    const outcome = await this.db.tx(async (client) => {
      const userResult = await client.query<Row>("SELECT id, phone_e164 FROM user_accounts WHERE id = $1 FOR UPDATE", [actor.userId]);
      const user = userResult.rows[0];
      if (!user) return "missing";
      const selected = await client.query<Row>(
        "SELECT * FROM phone_verification_codes WHERE user_id = $1 AND consumed_at IS NULL " +
        "ORDER BY created_at DESC LIMIT 1 FOR UPDATE",
        [actor.userId],
      );
      const code = selected.rows[0];
      if (!code) return "invalid";
      const maxAttempts = this.positiveInteger("CHATAPP_MAX_VERIFICATION_CODE_ATTEMPTS", 5);
      if (new Date(String(code.expires_at)).getTime() <= now.getTime() ||
          Number(code.failed_attempts) >= maxAttempts) {
        await client.query("UPDATE phone_verification_codes SET consumed_at = $1 WHERE id = $2", [now, code.id]);
        return "invalid";
      }
      if (!verificationCodeMatches(request.code, code.code_hash as Buffer)) {
        await client.query(
          "UPDATE phone_verification_codes SET failed_attempts = failed_attempts + 1, " +
          "consumed_at = CASE WHEN failed_attempts + 1 >= $1 THEN $2 ELSE consumed_at END WHERE id = $3",
          [maxAttempts, now, code.id],
        );
        return "invalid";
      }
      const phoneExists = await client.query(
        "SELECT 1 FROM user_accounts WHERE phone_e164 = $1 AND id <> $2",
        [code.phone_e164, actor.userId],
      );
      if (phoneExists.rowCount) return "taken";
      await client.query(
        "UPDATE user_accounts SET phone_e164 = $1, updated_at = $2 WHERE id = $3",
        [code.phone_e164, now, actor.userId],
      );
      await client.query("UPDATE phone_verification_codes SET consumed_at = $1 WHERE id = $2", [now, code.id]);
      return "ok";
    });
    if (outcome === "missing") throw notFound("USER_NOT_FOUND");
    if (outcome === "taken") {
      throw conflict("PHONE_ALREADY_REGISTERED", "Số điện thoại này đã được dùng cho một tài khoản khác.");
    }
    if (outcome !== "ok") {
      throw badRequest("PHONE_VERIFICATION_CODE_INVALID", "Mã xác thực SMS không đúng hoặc đã hết hạn.");
    }
  }

  latestLocalSms(actor: AuthenticatedActor, phone: string | undefined): Record<string, unknown> {
    if (!isLocalProfile()) throw notFound("LOCAL_DEMO_SMS_NOT_FOUND");
    if (!phone || phone.length > 40) throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    const phoneE164 = normalizePhoneE164(phone);
    const item = this.localSms.latestFor(actor.userId, phoneE164);
    if (!item) throw notFound("LOCAL_DEMO_SMS_NOT_FOUND");
    return { phoneE164: item.phoneE164, code: item.code, expiresAt: item.expiresAt };
  }

  async listDevices(actor: AuthenticatedActor): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT d.id AS device_id, d.label, d.location_city, d.location_country, " +
      "min(s.created_at) AS first_logged_in_at, " +
      "max(coalesce(s.rotated_at, s.created_at)) AS last_active_at, count(s.id)::integer AS active_session_count " +
      "FROM devices d JOIN auth_sessions s ON s.device_id = d.id " +
      "WHERE d.user_id = $1 AND d.device_status = 'ACTIVE' AND s.user_id = $1 " +
      "AND s.revoked_at IS NULL AND s.refresh_expires_at > now() " +
      "GROUP BY d.id, d.label, d.location_city, d.location_country ORDER BY last_active_at DESC",
      [actor.userId],
    );
    return result.rows.map((row) => ({
      deviceId: row.device_id,
      label: row.label,
      city: row.location_city,
      country: row.location_country,
      firstLoggedInAt: row.first_logged_in_at,
      lastActiveAt: row.last_active_at,
      activeSessionCount: Number(row.active_session_count),
      currentDevice: String(row.device_id) === actor.deviceId,
    }));
  }

  async logoutOtherDevice(actor: AuthenticatedActor, deviceId: string): Promise<void> {
    if (deviceId === actor.deviceId) {
      throw badRequest("CURRENT_DEVICE_LOGOUT_NOT_ALLOWED", "Hãy dùng nút đăng xuất hiện tại để đăng xuất khỏi thiết bị này.");
    }
    const revoked = await this.db.tx(async (client) => {
      const device = await client.query(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'ACTIVE' FOR UPDATE",
        [deviceId, actor.userId],
      );
      if (!device.rowCount) return 0;
      const result = await client.query(
        "UPDATE auth_sessions SET revoked_at = now() WHERE user_id = $1 AND device_id = $2 " +
        "AND revoked_at IS NULL AND refresh_expires_at > now() RETURNING id",
        [actor.userId, deviceId],
      );
      if ((result.rowCount || 0) > 0) {
        await client.query("DELETE FROM device_push_tokens WHERE user_id = $1 AND device_id = $2", [actor.userId, deviceId]);
      }
      return result.rowCount || 0;
    });
    if (revoked === 0) throw notFound("DEVICE_SESSION_NOT_FOUND");
  }

  async listPendingDeviceSync(actor: AuthenticatedActor): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT d.id, d.label, d.key_version, d.fingerprint, d.agreement_public_key, d.signing_public_key, d.public_key_signature, " +
      "d.location_city, d.location_country, d.last_seen_at, r.id AS switch_request_id, r.created_at AS requested_at " +
      "FROM devices d JOIN device_switch_requests r ON r.target_device_id = d.id " +
      "AND r.user_id = d.user_id WHERE d.user_id = $1 AND d.device_status = 'PENDING_SYNC' " +
      "AND r.source_device_id = $2 AND r.expires_at > now() " +
      "AND r.status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY') " +
      "ORDER BY d.created_at ASC",
      [actor.userId, actor.deviceId],
    );
    return result.rows.map((row) => ({
      deviceId: row.id,
      requestId: row.switch_request_id,
      keyVersion: Number(row.key_version),
      label: row.label,
      fingerprint: row.fingerprint,
      city: row.location_city,
      country: row.location_country,
      lastActiveAt: row.last_seen_at,
      requestedAt: row.requested_at,
      agreementPublicKey: Buffer.from(row.agreement_public_key as Buffer).toString("base64url"),
      signingPublicKey: Buffer.from(row.signing_public_key as Buffer).toString("base64url"),
      publicKeySignature: Buffer.from(row.public_key_signature as Buffer).toString("base64url"),
    }));
  }

  async listConversationKeyVersions(actor: AuthenticatedActor): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT e.conversation_id, e.membership_version, e.epoch_id FROM conversation_key_epochs e " +
      "JOIN conversation_members m ON m.conversation_id = e.conversation_id AND m.user_id = $1 " +
      "JOIN conversation_key_envelopes ke ON ke.conversation_id = e.conversation_id " +
      "AND ke.membership_version = e.membership_version AND ke.recipient_device_id = $2 " +
      "WHERE m.member_status = 'ACTIVE' AND m.joined_membership_version <= e.membership_version " +
      "AND (m.left_membership_version IS NULL OR m.left_membership_version > e.membership_version) " +
      "ORDER BY e.conversation_id, e.membership_version",
      [actor.userId, actor.deviceId],
    );
    return result.rows.map((row) => ({
      conversationId: row.conversation_id,
      membershipVersion: Number(row.membership_version),
      epochId: row.epoch_id,
    }));
  }

  async legacyMessageKeyPage(actor: AuthenticatedActor, afterId?: string): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT m.id, m.conversation_id, m.client_message_id, m.sender_device_id, m.membership_version, " +
      "m.packet_kind, e.ephemeral_public_key, e.hkdf_salt, e.nonce, e.encrypted_content_key " +
      "FROM encrypted_messages m " +
      "JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = $1 " +
      "JOIN message_key_envelopes e ON e.message_id = m.id AND e.recipient_device_id = $2 " +
      "WHERE m.protocol_version = 1 AND ($3::uuid IS NULL OR m.id > $3::uuid) " +
      "AND cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= m.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > m.membership_version) " +
      "ORDER BY m.id ASC LIMIT 100",
      [actor.userId, actor.deviceId, afterId || null],
    );
    return result.rows.map((row) => ({
      messageId: row.id,
      conversationId: row.conversation_id,
      clientMessageId: row.client_message_id,
      senderDeviceId: row.sender_device_id,
      membershipVersion: Number(row.membership_version),
      packetKind: row.packet_kind,
      recipientEnvelope: this.syncEnvelopeResponse(row),
    }));
  }

  async legacyAttachmentKeyPage(actor: AuthenticatedActor, afterId?: string): Promise<Array<Record<string, unknown>>> {
    const result = await this.db.query<Row>(
      "SELECT a.id, a.conversation_id, a.uploader_device_id, a.membership_version, " +
      "e.ephemeral_public_key, e.hkdf_salt, e.nonce, e.encrypted_file_key " +
      "FROM attachments a " +
      "JOIN conversation_members cm ON cm.conversation_id = a.conversation_id AND cm.user_id = $1 " +
      "JOIN attachment_key_envelopes e ON e.attachment_id = a.id AND e.recipient_device_id = $2 " +
      "WHERE a.protocol_version = 1 AND a.attachment_status = 'READY' " +
      "AND ($3::uuid IS NULL OR a.id > $3::uuid) " +
      "AND cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= a.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > a.membership_version) " +
      "ORDER BY a.id ASC LIMIT 100",
      [actor.userId, actor.deviceId, afterId || null],
    );
    return result.rows.map((row) => ({
      attachmentId: row.id,
      conversationId: row.conversation_id,
      uploaderDeviceId: row.uploader_device_id,
      membershipVersion: Number(row.membership_version),
      recipientEnvelope: this.syncEnvelopeResponse(row, "encrypted_file_key"),
    }));
  }

  private async requireQrDeviceSyncAuthorization(client: SqlClient, actor: AuthenticatedActor, deviceId: string): Promise<void> {
    const authorization = await client.query(
      "SELECT q.id FROM device_switch_qr_challenges q JOIN device_switch_requests r ON r.id=q.target_request_id " +
      "WHERE r.user_id=$1 AND r.source_device_id=$2 AND r.target_device_id=$3 " +
      "AND q.user_id=r.user_id AND q.source_device_id=r.source_device_id AND q.source_session_id=$4 " +
      "AND q.verified_at IS NOT NULL AND q.cancelled_at IS NULL FOR UPDATE OF q",
      [actor.userId, actor.deviceId, deviceId, actor.sessionId],
    );
    if (!authorization.rowCount) throw notFound("DEVICE_SWITCH_REQUEST_NOT_FOUND");
  }

  async approveDeviceSync(actor: AuthenticatedActor, deviceId: string, request: ApproveDeviceSyncDto): Promise<void> {
    await this.db.tx(async (client) => {
      await this.requireQrDeviceSyncAuthorization(client, actor, deviceId);
      const deviceResult = await client.query<Row>(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'PENDING_SYNC' FOR UPDATE",
        [deviceId, actor.userId],
      );
      if (!deviceResult.rowCount) throw notFound("PENDING_DEVICE_NOT_FOUND");
      const switchResult = await client.query<Row>(
        "SELECT r.id, r.source_password_verified_at FROM device_switch_requests r " +
        "WHERE r.user_id = $1 AND r.source_device_id = $2 AND r.target_device_id = $3 " +
        "AND r.status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY') FOR UPDATE OF r",
        [actor.userId, actor.deviceId, deviceId],
      );
      if (!switchResult.rowCount) throw notFound("DEVICE_SWITCH_REQUEST_NOT_FOUND");
      const passwordVerifiedAt = switchResult.rows[0].source_password_verified_at;
      if (passwordVerifiedAt == null || Date.now() - new Date(String(passwordVerifiedAt)).getTime() > 60 * 60_000) {
        throw conflict("DEVICE_SWITCH_PASSWORD_REAUTH_REQUIRED", "Xác thực lại OTP trước khi chuyển khóa.");
      }
      await this.requireSourceDeviceKeyCoverage(client, actor);
      await client.query(
        "UPDATE device_switch_requests SET status = 'TRANSFERRING_KEYS', approved_at = coalesce(approved_at, now()) " +
        "WHERE id = $1",
        [switchResult.rows[0].id],
      );
      const expectedResult = await client.query<Row>(
        "SELECT e.conversation_id, e.membership_version, e.epoch_id FROM conversation_key_epochs e " +
        "JOIN conversation_members m ON m.conversation_id = e.conversation_id AND m.user_id = $1 " +
        "WHERE m.member_status = 'ACTIVE' AND m.joined_membership_version <= e.membership_version " +
        "AND (m.left_membership_version IS NULL OR m.left_membership_version > e.membership_version) " +
        "ORDER BY e.conversation_id, e.membership_version",
        [actor.userId],
      );
      const expected = new Map(expectedResult.rows.map((row) => [
        String(row.conversation_id) + ":" + Number(row.membership_version),
        String(row.epoch_id),
      ]));
      const supplied = request.conversationKeys || [];
      const seen = new Set<string>();
      if (supplied.length !== expected.size) {
        throw badRequest("DEVICE_SYNC_KEYS_INCOMPLETE", "Device sync must include every conversation key version.");
      }
      for (const item of supplied) {
        const conversationId = item.conversationId.toLowerCase();
        const key = conversationId + ":" + item.membershipVersion;
        if (seen.has(key) || expected.get(key) !== item.epochId.toLowerCase()) {
          throw badRequest("DEVICE_SYNC_KEYS_INVALID", "Device sync keys do not match the required conversation key versions.");
        }
        seen.add(key);
        const ephemeral = decodeBase64Url(item.ephemeralPublicKey, 2048, "ephemeralPublicKey");
        const salt = decodeExact(item.hkdfSalt, 32, "hkdfSalt");
        const nonce = decodeExact(item.nonce, 12, "nonce");
        const encryptedKey = decodeBase64Url(item.encryptedContentKey, 128, "encryptedContentKey");
        if (encryptedKey.length !== 48) {
          throw badRequest("DEVICE_SYNC_KEY_ENVELOPE_INVALID", "The device sync key envelope is invalid.");
        }
        await client.query(
          "INSERT INTO conversation_key_envelopes (conversation_id, membership_version, recipient_device_id, " +
          "sender_device_id, ephemeral_public_key, hkdf_salt, nonce, encrypted_conversation_key, created_at) " +
          "VALUES ($1, $2, $3, $4, $5, $6, $7, $8, now()) " +
          "ON CONFLICT (conversation_id, membership_version, recipient_device_id) DO UPDATE SET " +
          "sender_device_id = EXCLUDED.sender_device_id, ephemeral_public_key = EXCLUDED.ephemeral_public_key, " +
          "hkdf_salt = EXCLUDED.hkdf_salt, nonce = EXCLUDED.nonce, " +
          "encrypted_conversation_key = EXCLUDED.encrypted_conversation_key, created_at = EXCLUDED.created_at",
          [conversationId, item.membershipVersion, deviceId, actor.deviceId, ephemeral, salt, nonce, encryptedKey],
        );
      }
    });
  }

  async saveLegacyDeviceSyncEnvelopes(
    actor: AuthenticatedActor,
    deviceId: string,
    request: DeviceSyncLegacyEnvelopeBatchDto,
  ): Promise<void> {
    if (deviceId === actor.deviceId) throw badRequest("DEVICE_SYNC_TARGET_IS_CURRENT", "The current device cannot be its own sync target.");
    const messageEnvelopes = request.messageEnvelopes || [];
    const attachmentEnvelopes = request.attachmentEnvelopes || [];
    if (new Set(messageEnvelopes.map((item) => item.messageId.toLowerCase())).size !== messageEnvelopes.length ||
        new Set(attachmentEnvelopes.map((item) => item.attachmentId.toLowerCase())).size !== attachmentEnvelopes.length) {
      throw badRequest("DEVICE_SYNC_DUPLICATE_LEGACY_KEY", "Each legacy key can be transferred only once per batch.");
    }
    await this.db.tx(async (client) => {
      await this.requireQrDeviceSyncAuthorization(client, actor, deviceId);
      const target = await client.query(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'PENDING_SYNC' FOR UPDATE",
        [deviceId, actor.userId],
      );
      if (!target.rowCount) throw notFound("PENDING_DEVICE_NOT_FOUND");
      const switchRequest = await client.query(
        "SELECT id FROM device_switch_requests WHERE user_id = $1 AND source_device_id = $2 " +
        "AND target_device_id = $3 AND status = 'TRANSFERRING_KEYS' FOR UPDATE",
        [actor.userId, actor.deviceId, deviceId],
      );
      if (!switchRequest.rowCount) throw notFound("DEVICE_SWITCH_REQUEST_NOT_FOUND");
      for (const item of messageEnvelopes) {
        const messageId = item.messageId.toLowerCase();
        const allowed = await client.query(
          "SELECT 1 FROM encrypted_messages m " +
          "JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = $2 " +
          "JOIN message_key_envelopes source ON source.message_id = m.id AND source.recipient_device_id = $3 " +
          "WHERE m.id = $1 AND m.protocol_version = 1 " +
          "AND cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= m.membership_version " +
          "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > m.membership_version)",
          [messageId, actor.userId, actor.deviceId],
        );
        if (!allowed.rowCount) throw forbidden("LEGACY_MESSAGE_KEY_SYNC_DENIED");
        const envelope = this.decodeSyncEnvelope(item);
        await client.query(
          "INSERT INTO message_key_envelopes (id, message_id, recipient_device_id, ephemeral_public_key, " +
          "hkdf_salt, nonce, encrypted_content_key, created_at) VALUES ($1, $2, $3, $4, $5, $6, $7, now()) " +
          "ON CONFLICT (message_id, recipient_device_id) DO UPDATE SET " +
          "ephemeral_public_key = EXCLUDED.ephemeral_public_key, hkdf_salt = EXCLUDED.hkdf_salt, " +
          "nonce = EXCLUDED.nonce, encrypted_content_key = EXCLUDED.encrypted_content_key, created_at = EXCLUDED.created_at",
          [randomUUID(), messageId, deviceId, envelope.ephemeral, envelope.salt, envelope.nonce, envelope.key],
        );
      }
      for (const item of attachmentEnvelopes) {
        const attachmentId = item.attachmentId.toLowerCase();
        const allowed = await client.query(
          "SELECT 1 FROM attachments a " +
          "JOIN conversation_members cm ON cm.conversation_id = a.conversation_id AND cm.user_id = $2 " +
          "JOIN attachment_key_envelopes source ON source.attachment_id = a.id AND source.recipient_device_id = $3 " +
          "WHERE a.id = $1 AND a.protocol_version = 1 AND a.attachment_status = 'READY' " +
          "AND cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= a.membership_version " +
          "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > a.membership_version)",
          [attachmentId, actor.userId, actor.deviceId],
        );
        if (!allowed.rowCount) throw forbidden("LEGACY_ATTACHMENT_KEY_SYNC_DENIED");
        const envelope = this.decodeSyncEnvelope(item);
        await client.query(
          "INSERT INTO attachment_key_envelopes (id, attachment_id, recipient_device_id, ephemeral_public_key, " +
          "hkdf_salt, nonce, encrypted_file_key, created_at) VALUES ($1, $2, $3, $4, $5, $6, $7, now()) " +
          "ON CONFLICT (attachment_id, recipient_device_id) DO UPDATE SET " +
          "ephemeral_public_key = EXCLUDED.ephemeral_public_key, hkdf_salt = EXCLUDED.hkdf_salt, " +
          "nonce = EXCLUDED.nonce, encrypted_file_key = EXCLUDED.encrypted_file_key, created_at = EXCLUDED.created_at",
          [randomUUID(), attachmentId, deviceId, envelope.ephemeral, envelope.salt, envelope.nonce, envelope.key],
        );
      }
    });
  }

  async completeDeviceSync(actor: AuthenticatedActor, deviceId: string): Promise<void> {
    if (deviceId === actor.deviceId) throw badRequest("DEVICE_SYNC_TARGET_IS_CURRENT", "The current device cannot be its own sync target.");
    await this.db.tx(async (client) => {
      await this.requireQrDeviceSyncAuthorization(client, actor, deviceId);
      const target = await client.query(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'PENDING_SYNC' FOR UPDATE",
        [deviceId, actor.userId],
      );
      if (!target.rowCount) throw notFound("PENDING_DEVICE_NOT_FOUND");
      const switchRequest = await client.query(
        "SELECT id FROM device_switch_requests WHERE user_id = $1 AND source_device_id = $2 " +
        "AND target_device_id = $3 AND status = 'TRANSFERRING_KEYS' FOR UPDATE",
        [actor.userId, actor.deviceId, deviceId],
      );
      if (!switchRequest.rowCount) throw notFound("DEVICE_SWITCH_REQUEST_NOT_FOUND");
      await this.requireCompleteDeviceSync(client, actor, deviceId);
      await client.query(
        "UPDATE device_switch_requests SET status = 'KEYS_READY', keys_ready_at = now() WHERE id = $1",
        [switchRequest.rows[0].id],
      );
    });
  }

  async rejectDeviceSync(actor: AuthenticatedActor, deviceId: string): Promise<void> {
    await this.db.tx(async (client) => {
      const result = await client.query(
        "UPDATE device_switch_requests SET status = 'REJECTED' " +
        "WHERE user_id = $1 AND source_device_id = $2 AND target_device_id = $3 " +
        "AND status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY') RETURNING id",
        [actor.userId, actor.deviceId, deviceId],
      );
      if (!result.rowCount) throw notFound("DEVICE_SWITCH_REQUEST_NOT_FOUND");
    });
  }

  async replaceAvatar(actor: AuthenticatedActor, jpeg: Buffer): Promise<void> {
    if (jpeg.length === 0) throw badRequest("PROFILE_AVATAR_EMPTY", "Ảnh đại diện không được để trống.");
    if (jpeg.length > 524288) {
      throw new DomainError(413, "PROFILE_AVATAR_TOO_LARGE", "Ảnh đại diện vượt quá dung lượng cho phép.");
    }
    const dimensions = jpegDimensions(jpeg);
    if (!dimensions || dimensions.width > 2048 || dimensions.height > 2048 ||
        dimensions.width * dimensions.height > 4000000) {
      throw badRequest("PROFILE_AVATAR_INVALID", "Ảnh đại diện phải là ảnh JPEG hợp lệ.");
    }
    const digest = sha256(jpeg);
    const recipients = await this.db.tx(async (client) => {
      await client.query(
        "INSERT INTO profile_avatars (user_id, content_type, image_bytes, byte_size, sha256, updated_at) " +
        "VALUES ($1, 'image/jpeg', $2, $3, $4, now()) " +
        "ON CONFLICT (user_id) DO UPDATE SET content_type = 'image/jpeg', image_bytes = EXCLUDED.image_bytes, " +
        "byte_size = EXCLUDED.byte_size, sha256 = EXCLUDED.sha256, updated_at = now()",
        [actor.userId, jpeg, jpeg.length, digest],
      );
      return this.avatarNotificationRecipients(client, actor.userId);
    });
    this.realtime.publishProfileAvatarChanged(actor.userId, [actor.userId, ...recipients], true);
  }

  async currentAvatar(actor: AuthenticatedActor): Promise<Buffer> {
    const result = await this.db.query<{ image_bytes: Buffer }>(
      "SELECT image_bytes FROM profile_avatars WHERE user_id = $1",
      [actor.userId],
    );
    if (!result.rowCount) throw notFound("PROFILE_AVATAR_NOT_FOUND");
    return Buffer.from(result.rows[0].image_bytes);
  }

  async removeAvatar(actor: AuthenticatedActor): Promise<void> {
    const recipients = await this.db.tx(async (client) => {
      await client.query("DELETE FROM profile_avatars WHERE user_id = $1", [actor.userId]);
      return this.avatarNotificationRecipients(client, actor.userId);
    });
    this.realtime.publishProfileAvatarChanged(actor.userId, [actor.userId, ...recipients], false);
  }

  async peerAvatar(
    actor: AuthenticatedActor,
    userId: string,
    searchQuery?: string,
  ): Promise<{ imageBytes: Buffer; etag: string }> {
    const criteria = searchQuery === undefined ? null : this.userSearchCriteria(searchQuery);
    const result = await this.db.query<{ image_bytes: Buffer; etag: string }>(
      "SELECT avatar.image_bytes, encode(avatar.sha256, 'hex') AS etag " +
      "FROM profile_avatars avatar " +
      "JOIN user_accounts owner ON owner.id = avatar.user_id AND owner.account_status = 'ACTIVE' " +
      "WHERE avatar.user_id = $1 AND (" +
      "  $2::uuid = $1::uuid OR (" +
      "    NOT EXISTS (SELECT 1 FROM friendships blocked " +
      "        WHERE blocked.user_low_id = LEAST($1::uuid, $2::uuid) " +
      "        AND blocked.user_high_id = GREATEST($1::uuid, $2::uuid) " +
      "        AND blocked.friendship_status = 'BLOCKED') " +
      "      AND (" +
      "        EXISTS (SELECT 1 FROM friendships friendship " +
      "          WHERE friendship.user_low_id = LEAST($1::uuid, $2::uuid) " +
      "          AND friendship.user_high_id = GREATEST($1::uuid, $2::uuid) " +
      "          AND friendship.friendship_status IN ('ACCEPTED', 'PENDING')) " +
      "        OR EXISTS (SELECT 1 FROM conversation_members mine " +
      "          JOIN conversations conversation ON conversation.id = mine.conversation_id " +
      "            AND (conversation.conversation_status = 'ACTIVE' OR " +
      "              (conversation.conversation_type = 'GROUP' AND conversation.conversation_status = 'CLOSED')) " +
      "          JOIN conversation_members peer ON peer.conversation_id = mine.conversation_id " +
      "            AND peer.user_id = $1::uuid " +
      "            AND (peer.member_status = 'ACTIVE' OR conversation.conversation_type = 'GROUP') " +
      "          WHERE mine.user_id = $2::uuid AND mine.member_status = 'ACTIVE') " +
      "        OR ($3::text IS NOT NULL AND EXISTS (SELECT 1 FROM (" +
      "          SELECT candidate.id FROM user_accounts candidate " +
      "          WHERE candidate.account_status = 'ACTIVE' " +
      "          AND NOT EXISTS (SELECT 1 FROM friendships blocked_candidate " +
      "            WHERE blocked_candidate.user_low_id = LEAST(candidate.id, $2::uuid) " +
      "            AND blocked_candidate.user_high_id = GREATEST(candidate.id, $2::uuid) " +
      "            AND blocked_candidate.friendship_status = 'BLOCKED') " +
      "          AND (candidate.display_name ILIKE '%' || $3 || '%' ESCAPE '!' " +
      "            OR candidate.handle ILIKE '%' || $3 || '%' ESCAPE '!' " +
      "            OR ($4::text IS NOT NULL AND lower(candidate.email) = $4) " +
      "            OR ($5::text IS NOT NULL AND candidate.phone_e164 = $5)) " +
      "          ORDER BY candidate.handle ASC LIMIT 20" +
      "        ) searchable WHERE searchable.id = $1::uuid)) " +
      "      ) " +
      "  ) " +
      ")",
      [userId, actor.userId, criteria?.escapedQuery ?? null,
        criteria?.emailLookup ?? null, criteria?.phoneLookup ?? null],
    );
    if (!result.rowCount) throw notFound("PROFILE_AVATAR_NOT_FOUND");
    return {
      imageBytes: Buffer.from(result.rows[0].image_bytes),
      etag: `\"${result.rows[0].etag}\"`,
    };
  }

  private async avatarNotificationRecipients(client: SqlClient, userId: string): Promise<string[]> {
    const result = await client.query<{ user_id: string }>(
      "SELECT DISTINCT candidate.user_id FROM (" +
      "  SELECT CASE WHEN friendship.user_low_id = $1 THEN friendship.user_high_id " +
      "    ELSE friendship.user_low_id END AS user_id " +
      "  FROM friendships friendship " +
      "  WHERE (friendship.user_low_id = $1 OR friendship.user_high_id = $1) " +
      "    AND friendship.friendship_status IN ('ACCEPTED', 'PENDING') " +
      "  UNION " +
      "  SELECT peer.user_id FROM conversation_members mine " +
      "  JOIN conversations conversation ON conversation.id = mine.conversation_id " +
      "    AND conversation.conversation_status = 'ACTIVE' " +
      "  JOIN conversation_members peer ON peer.conversation_id = mine.conversation_id " +
      "    AND peer.member_status = 'ACTIVE' " +
      "  WHERE mine.user_id = $1 AND mine.member_status = 'ACTIVE' AND peer.user_id <> $1 " +
      ") candidate " +
      "JOIN user_accounts account ON account.id = candidate.user_id AND account.account_status = 'ACTIVE' " +
      "WHERE NOT EXISTS (SELECT 1 FROM friendships blocked " +
      "  WHERE blocked.user_low_id = LEAST($1, candidate.user_id) " +
      "  AND blocked.user_high_id = GREATEST($1, candidate.user_id) " +
      "  AND blocked.friendship_status = 'BLOCKED')",
      [userId],
    );
    return result.rows.map((row) => row.user_id);
  }

  private normalizeBio(rawBio: string | null | undefined): string | null {
    if (rawBio == null) return null;
    const normalized = rawBio.replace(/\r\n/g, "\n").replace(/\r/g, "\n").trim();
    if (!normalized) return null;
    for (const value of normalized) {
      const code = value.charCodeAt(0);
      if ((code < 32 && code !== 9 && code !== 10) || (code >= 127 && code <= 159)) {
        throw badRequest("BIO_INVALID", "Giới thiệu ngắn chứa ký tự không hợp lệ.");
      }
    }
    return normalized;
  }

  private async requireSourceDeviceKeyCoverage(
    client: SqlClient,
    actor: AuthenticatedActor,
  ): Promise<void> {
    const epochs = await client.query<{ expected: string; available: string }>(
      "SELECT count(*)::text AS expected, count(source.recipient_device_id)::text AS available " +
      "FROM conversation_key_epochs e " +
      "JOIN conversation_members cm ON cm.conversation_id = e.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN conversation_key_envelopes source ON source.conversation_id = e.conversation_id " +
      "AND source.membership_version = e.membership_version AND source.recipient_device_id = $2 " +
      "WHERE cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= e.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > e.membership_version)",
      [actor.userId, actor.deviceId],
    );
    const messages = await client.query<{ expected: string; available: string }>(
      "SELECT count(*)::text AS expected, count(source.message_id)::text AS available " +
      "FROM encrypted_messages m " +
      "JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN message_key_envelopes source ON source.message_id = m.id AND source.recipient_device_id = $2 " +
      "WHERE m.protocol_version = 1 AND cm.member_status = 'ACTIVE' " +
      "AND cm.joined_membership_version <= m.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > m.membership_version)",
      [actor.userId, actor.deviceId],
    );
    const attachments = await client.query<{ expected: string; available: string }>(
      "SELECT count(*)::text AS expected, count(source.attachment_id)::text AS available " +
      "FROM attachments a " +
      "JOIN conversation_members cm ON cm.conversation_id = a.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN attachment_key_envelopes source ON source.attachment_id = a.id AND source.recipient_device_id = $2 " +
      "WHERE a.protocol_version = 1 AND a.attachment_status = 'READY' AND cm.member_status = 'ACTIVE' " +
      "AND cm.joined_membership_version <= a.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > a.membership_version)",
      [actor.userId, actor.deviceId],
    );
    const complete = [epochs.rows[0], messages.rows[0], attachments.rows[0]]
      .every((row) => row && row.expected === row.available);
    if (!complete) {
      throw conflict("DEVICE_SYNC_SOURCE_KEYS_INCOMPLETE",
        "Thiết bị hiện tại không giữ đủ khóa lịch sử. Hãy dùng thiết bị đang giữ các khóa còn thiếu.");
    }
  }

  private async requireCompleteDeviceSync(client: SqlClient, actor: AuthenticatedActor, deviceId: string): Promise<void> {
    const epochs = await client.query<{ expected: string; transferred: string }>(
      "SELECT count(*)::text AS expected, count(target.recipient_device_id)::text AS transferred " +
      "FROM conversation_key_epochs e " +
      "JOIN conversation_members cm ON cm.conversation_id = e.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN conversation_key_envelopes target ON target.conversation_id = e.conversation_id " +
      "AND target.membership_version = e.membership_version AND target.recipient_device_id = $2 " +
      "WHERE cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= e.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > e.membership_version)",
      [actor.userId, deviceId],
    );
    const messageKeys = await client.query<{ expected: string; transferred: string }>(
      "SELECT count(*)::text AS expected, count(target.message_id)::text AS transferred " +
      "FROM encrypted_messages m " +
      "JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN message_key_envelopes target ON target.message_id = m.id AND target.recipient_device_id = $2 " +
      "WHERE m.protocol_version = 1 AND cm.member_status = 'ACTIVE' " +
      "AND cm.joined_membership_version <= m.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > m.membership_version)",
      [actor.userId, deviceId],
    );
    const attachmentKeys = await client.query<{ expected: string; transferred: string }>(
      "SELECT count(*)::text AS expected, count(target.attachment_id)::text AS transferred " +
      "FROM attachments a " +
      "JOIN conversation_members cm ON cm.conversation_id = a.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN attachment_key_envelopes target ON target.attachment_id = a.id AND target.recipient_device_id = $2 " +
      "WHERE a.protocol_version = 1 AND a.attachment_status = 'READY' AND cm.member_status = 'ACTIVE' " +
      "AND cm.joined_membership_version <= a.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > a.membership_version)",
      [actor.userId, deviceId],
    );
    const epochsExpected = Number(epochs.rows[0]?.expected || 0);
    const epochsTransferred = Number(epochs.rows[0]?.transferred || 0);
    const messagesExpected = Number(messageKeys.rows[0]?.expected || 0);
    const messagesTransferred = Number(messageKeys.rows[0]?.transferred || 0);
    const attachmentsExpected = Number(attachmentKeys.rows[0]?.expected || 0);
    const attachmentsTransferred = Number(attachmentKeys.rows[0]?.transferred || 0);
    if (epochsExpected !== epochsTransferred || messagesExpected !== messagesTransferred ||
        attachmentsExpected !== attachmentsTransferred) {
      throw conflict("DEVICE_SYNC_KEYS_INCOMPLETE", "The device must receive all authorized conversation and legacy message keys before activation.");
    }
  }

  private decodeSyncEnvelope(envelope: DeviceSyncEnvelopeFieldsDto): {
    ephemeral: Buffer; salt: Buffer; nonce: Buffer; key: Buffer;
  } {
    const ephemeral = decodeBase64Url(envelope.ephemeralPublicKey, 2048, "ephemeralPublicKey");
    const salt = decodeExact(envelope.hkdfSalt, 32, "hkdfSalt");
    const nonce = decodeExact(envelope.nonce, 12, "envelopeNonce");
    const key = decodeBase64Url(envelope.encryptedContentKey, 128, "encryptedContentKey");
    if (key.length !== 48) {
      throw badRequest("DEVICE_SYNC_KEY_ENVELOPE_INVALID", "The device sync key envelope is invalid.");
    }
    return { ephemeral, salt, nonce, key };
  }

  private syncEnvelopeResponse(row: Row, encryptedKeyColumn = "encrypted_content_key"): Record<string, string> {
    return {
      ephemeralPublicKey: Buffer.from(row.ephemeral_public_key as Buffer).toString("base64url"),
      hkdfSalt: Buffer.from(row.hkdf_salt as Buffer).toString("base64url"),
      nonce: Buffer.from(row.nonce as Buffer).toString("base64url"),
      encryptedContentKey: Buffer.from(row[encryptedKeyColumn] as Buffer).toString("base64url"),
    };
  }

  private positiveInteger(name: string, fallback: number): number {
    const parsed = Number(process.env[name] || fallback);
    return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : fallback;
  }
}

function jpegDimensions(bytes: Buffer): { width: number; height: number } | undefined {
  if (bytes.length < 4 || bytes[0] !== 0xff || bytes[1] !== 0xd8) return undefined;
  const startOfFrame = new Set([0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf]);
  let offset = 2;
  while (offset + 4 <= bytes.length) {
    if (bytes[offset] !== 0xff) return undefined;
    while (bytes[offset] === 0xff) offset++;
    const marker = bytes[offset++];
    if (marker === 0xd9 || marker === 0xda) return undefined;
    if (marker === 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
    if (offset + 2 > bytes.length) return undefined;
    const segmentLength = bytes.readUInt16BE(offset);
    if (segmentLength < 2 || offset + segmentLength > bytes.length) return undefined;
    if (startOfFrame.has(marker)) {
      if (segmentLength < 7) return undefined;
      return {
        height: bytes.readUInt16BE(offset + 3),
        width: bytes.readUInt16BE(offset + 5),
      };
    }
    offset += segmentLength;
  }
  return undefined;
}

@Controller("v1")
@UseGuards(AuthGuard)
export class ProfileController {
  constructor(private readonly profiles: ProfileService) {}

  @Get("me")
  current(@Req() request: Request): Promise<Record<string, unknown>> {
    return this.profiles.current(requestActor(request));
  }

  @Patch("me")
  update(@Req() request: Request, @Body() body: ProfileUpdateDto): Promise<Record<string, unknown>> {
    return this.profiles.update(requestActor(request), body);
  }

  @Patch("me/phone")
  updatePhone(@Req() request: Request, @Body() body: PhoneUpdateDto): Promise<Record<string, unknown>> {
    return this.profiles.updatePhone(requestActor(request), body);
  }

  @Post("me/phone-verification/request")
  @HttpCode(HttpStatus.OK)
  requestPhone(@Req() request: Request, @Body() body: PhoneVerificationRequestDto): Promise<Record<string, unknown>> {
    return this.profiles.requestPhoneVerification(requestActor(request), body);
  }

  @Post("me/phone-verification/confirm")
  @HttpCode(HttpStatus.NO_CONTENT)
  confirmPhone(@Req() request: Request, @Body() body: PhoneVerificationConfirmDto): Promise<void> {
    return this.profiles.confirmPhoneVerification(requestActor(request), body);
  }

  @Get("me/phone-verification/local-demo-code")
  localDemoCode(
    @Req() request: Request,
    @Query("phone") phone: string | undefined,
  ): Record<string, unknown> {
    return this.profiles.latestLocalSms(requestActor(request), phone);
  }

  @Get("me/devices")
  devices(@Req() request: Request): Promise<Array<Record<string, unknown>>> {
    return this.profiles.listDevices(requestActor(request));
  }

  @Post("me/devices/:deviceId/logout")
  @HttpCode(HttpStatus.NO_CONTENT)
  logoutOtherDevice(
    @Req() request: Request,
    @Param("deviceId", new ParseUUIDPipe({ version: "4" })) deviceId: string,
  ): Promise<void> {
    return this.profiles.logoutOtherDevice(requestActor(request), deviceId);
  }

  @Get("me/devices/pending-sync")
  pendingDeviceSync(@Req() request: Request): Promise<Array<Record<string, unknown>>> {
    return this.profiles.listPendingDeviceSync(requestActor(request));
  }

  @Post("me/devices/:deviceId/approve-sync")
  @HttpCode(HttpStatus.NO_CONTENT)
  approveDeviceSync(
    @Req() request: Request,
    @Param("deviceId", new ParseUUIDPipe({ version: "4" })) deviceId: string,
    @Body() body: ApproveDeviceSyncDto,
  ): Promise<void> {
    return this.profiles.approveDeviceSync(requestActor(request), deviceId.toLowerCase(), body);
  }

  @Post("me/devices/:deviceId/sync-legacy-keys")
  @HttpCode(HttpStatus.NO_CONTENT)
  syncLegacyDeviceKeys(
    @Req() request: Request,
    @Param("deviceId", new ParseUUIDPipe({ version: "4" })) deviceId: string,
    @Body() body: DeviceSyncLegacyEnvelopeBatchDto,
  ): Promise<void> {
    return this.profiles.saveLegacyDeviceSyncEnvelopes(requestActor(request), deviceId.toLowerCase(), body);
  }

  @Post("me/devices/:deviceId/complete-sync")
  @HttpCode(HttpStatus.NO_CONTENT)
  completeDeviceSync(
    @Req() request: Request,
    @Param("deviceId", new ParseUUIDPipe({ version: "4" })) deviceId: string,
  ): Promise<void> {
    return this.profiles.completeDeviceSync(requestActor(request), deviceId.toLowerCase());
  }

  @Post("me/devices/:deviceId/reject-sync")
  @HttpCode(HttpStatus.NO_CONTENT)
  rejectDeviceSync(
    @Req() request: Request,
    @Param("deviceId", new ParseUUIDPipe({ version: "4" })) deviceId: string,
  ): Promise<void> {
    return this.profiles.rejectDeviceSync(requestActor(request), deviceId.toLowerCase());
  }

  @Get("me/key-sync-versions")
  keySyncVersions(@Req() request: Request): Promise<Array<Record<string, unknown>>> {
    return this.profiles.listConversationKeyVersions(requestActor(request));
  }

  @Get("me/key-sync/legacy-messages")
  legacyMessageKeyPage(
    @Req() request: Request,
    @Query("afterId") afterId: string | undefined,
  ): Promise<Array<Record<string, unknown>>> {
    const cursor = afterId?.trim().toLowerCase();
    if (cursor && !/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(cursor)) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    return this.profiles.legacyMessageKeyPage(requestActor(request), cursor);
  }

  @Get("me/key-sync/legacy-attachments")
  legacyAttachmentKeyPage(
    @Req() request: Request,
    @Query("afterId") afterId: string | undefined,
  ): Promise<Array<Record<string, unknown>>> {
    const cursor = afterId?.trim().toLowerCase();
    if (cursor && !/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(cursor)) {
      throw badRequest("VALIDATION_FAILED", "The request is invalid.");
    }
    return this.profiles.legacyAttachmentKeyPage(requestActor(request), cursor);
  }

  @Put("me/avatar")
  @HttpCode(HttpStatus.NO_CONTENT)
  async replaceAvatar(@Req() request: Request, @Res() response: Response): Promise<void> {
    if (request.header("Content-Type")?.split(";")[0].trim().toLowerCase() !== "image/jpeg") {
      throw new DomainError(415, "UNSUPPORTED_MEDIA_TYPE", "The avatar must be a JPEG image.");
    }
    const body = request.body;
    if (!Buffer.isBuffer(body)) throw badRequest("MALFORMED_REQUEST", "The request body is malformed.");
    await this.profiles.replaceAvatar(requestActor(request), body);
    response.status(HttpStatus.NO_CONTENT).send();
  }

  @Get("me/avatar")
  async avatar(@Req() request: Request, @Res() response: Response): Promise<void> {
    const bytes = await this.profiles.currentAvatar(requestActor(request));
    response.status(HttpStatus.OK).type("image/jpeg").set("Content-Length", String(bytes.length)).send(bytes);
  }

  @Delete("me/avatar")
  @HttpCode(HttpStatus.NO_CONTENT)
  async removeAvatar(@Req() request: Request, @Res() response: Response): Promise<void> {
    await this.profiles.removeAvatar(requestActor(request));
    response.status(HttpStatus.NO_CONTENT).send();
  }

  @Get("users/search")
  search(@Req() request: Request, @Query("query") query: string | undefined): Promise<Array<Record<string, unknown>>> {
    return this.profiles.search(requestActor(request), query);
  }

  @Get("users/:userId/avatar")
  async peerAvatar(
    @Req() request: Request,
    @Res() response: Response,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
    @Query("query") searchQuery?: string,
  ): Promise<void> {
    const avatar = await this.profiles.peerAvatar(
      requestActor(request), userId.toLowerCase(), searchQuery,
    );
    response.set("Cache-Control", "private, no-cache").set("ETag", avatar.etag);
    const ifNoneMatch = request.header("If-None-Match");
    const matches = ifNoneMatch?.split(",").some((candidate) => {
      const trimmed = candidate.trim();
      return trimmed === "*" || (trimmed.startsWith("W/") ? trimmed.slice(2) : trimmed) === avatar.etag;
    });
    if (matches) {
      response.status(HttpStatus.NOT_MODIFIED).end();
      return;
    }
    response.status(HttpStatus.OK).type("image/jpeg")
      .set("Content-Length", String(avatar.imageBytes.length))
      .send(avatar.imageBytes);
  }

  @Get("users/:userId/search-profile")
  searchProfile(
    @Req() request: Request,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
    @Query("query") query: string | undefined,
  ): Promise<Record<string, unknown>> {
    return this.profiles.searchProfile(requestActor(request), userId.toLowerCase(), query);
  }

  @Get("users/:userId/contact-profile")
  contactProfile(
    @Req() request: Request,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<Record<string, unknown>> {
    return this.profiles.contactProfile(requestActor(request), userId.toLowerCase());
  }

  @Get("conversations/:conversationId/members/:userId/profile")
  groupMemberProfile(
    @Req() request: Request,
    @Param("conversationId", new ParseUUIDPipe({ version: "4" })) conversationId: string,
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<Record<string, unknown>> {
    return this.profiles.groupMemberProfile(requestActor(request), conversationId.toLowerCase(), userId.toLowerCase());
  }

  @Get("users/:userId")
  user(
    @Param("userId", new ParseUUIDPipe({ version: "4" })) userId: string,
  ): Promise<Record<string, unknown>> {
    return this.profiles.publicProfile(userId);
  }
}
