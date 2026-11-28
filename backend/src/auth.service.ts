import { CanActivate, ExecutionContext, Injectable, Logger } from "@nestjs/common";
import { Request } from "express";
import {
  createCipheriv,
  createDecipheriv,
  createHash,
  createHmac,
  createPublicKey,
  randomBytes,
  randomInt,
  randomUUID,
  verify as verifySignature,
} from "node:crypto";
import * as argon2 from "argon2";
import { PoolClient, QueryResultRow } from "pg";
import {
  AuthenticatedActor,
  DomainError,
  badRequest,
  conflict,
  constantTimeEqual,
  decodeBase64Url,
  forbidden,
  hashToken,
  hmacSha256,
  newOpaqueToken,
  notFound,
  tooManyRequests,
  unauthorized,
} from "./common";
import { DatabaseService, SqlClient } from "./database";
import {
  AccountEcdhKeyDto,
  ChangePasswordDto,
  DeviceSwitchCompleteDto,
  DeviceSwitchAccountKeyProofDto,
  DeviceSwitchReauthDto,
  DeviceSwitchQrVerifyDto,
  DeviceSwitchQrRegisterDto,
  DeviceSwitchQrEnvelopeDto,
  DeviceRegistrationDto,
  EmailVerificationConfirmDto,
  EmailVerificationResendDto,
  LoginDto,
  PasswordResetConfirmDto,
  PasswordResetRequestDto,
  PasswordResetVerifyDto,
  PasswordChangeChallengeDto,
  PasswordChangeVerifyDto,
  RefreshDto,
  RegisterDto,
  RegistrationStartDto,
  RegistrationOtpDto,
  RegistrationResendDto,
  RegistrationDeviceDto,
  TotpCodeDto,
  TotpDisableDto,
  TotpLoginVerifyDto,
  TotpSetupDto,
} from "./auth.dto";
import {
  createTotpProvisioningUri,
  createTotpSecret,
  decryptTotpSecret,
  encryptTotpSecret,
  verifyTotpCode,
} from "./totp";

const LOCAL_OTP_PEPPER = "chatapp-local-demo-otp-pepper-not-for-production";
const EMAIL_KEY_CONTEXT = Buffer.from("ChatAppAndroid/email-otp-outbox/aes-256-gcm/v1", "utf8");
const EMAIL_CIPHER_CONTEXT = Buffer.from("ChatAppAndroid/email-otp-outbox/payload/v1", "utf8");
const DEVICE_ACTIVITY_WRITE_INTERVAL_MS = 60_000;
const ACCESS_TOKEN_TTL_MS = 60 * 60 * 1000;
const REFRESH_TOKEN_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const REGISTRATION_SETUP_TTL_MS = 10 * 60 * 1000;
const REGISTRATION_SETUP_CONTEXT = Buffer.from("ChatAppAndroid/registration-setup/v1", "utf8");

interface Row extends QueryResultRow {
  [key: string]: unknown;
}

interface StoredDevice {
  id: string;
  userId: string;
  label: string;
  agreementPublicKey: Buffer;
  signingPublicKey: Buffer;
  publicKeySignature: Buffer;
  fingerprint: string;
  keyVersion: number;
}

function configuredPepper(): Buffer {
  const configured = process.env.CHATAPP_VERIFICATION_CODE_PEPPER;
  if (configured && configured.trim()) return Buffer.from(configured, "utf8");
  if (isLocalProfile()) return Buffer.from(LOCAL_OTP_PEPPER, "utf8");
  throw new Error("CHATAPP_VERIFICATION_CODE_PEPPER is required.");
}

export function isLocalProfile(): boolean {
  return (process.env.CHATAPP_PROFILE || (process.env.NODE_ENV === "production" ? "production" : "local")) === "local";
}

function makeOtp(): string {
  return randomInt(0, 1000000).toString().padStart(6, "0");
}

function otpHash(code: string): Buffer {
  if (!/^[0-9]{6}$/.test(code)) throw new Error("OTP must contain six digits.");
  return hmacSha256(configuredPepper(), Buffer.from(code, "ascii"));
}

function accountEcdhKeyPayload(userId: string, keyVersion: number, publicKey: string): Buffer {
  return Buffer.from(`chatapp-v1|account-ecdh|${userId}|${keyVersion}|${publicKey}`, "utf8");
}

function deviceSwitchAccountKeyProofPayload(requestId: string, userId: string, deviceId: string): Buffer {
  return Buffer.from(`chatapp-v1|device-switch-account-key-proof|${requestId}|${userId}|${deviceId}`, "utf8");
}

export function nextVerificationCode(): string {
  return makeOtp();
}

export function hashVerificationCode(code: string): Buffer {
  return otpHash(code);
}

export function verificationCodeMatches(code: string, expected: Buffer): boolean {
  try {
    return constantTimeEqual(otpHash(code), expected);
  } catch {
    return false;
  }
}

function encryptQueuedOtp(code: string): Buffer {
  const nonce = randomBytes(12);
  const key = createHmac("sha256", configuredPepper()).update(EMAIL_KEY_CONTEXT).digest();
  const cipher = createCipheriv("aes-256-gcm", key, nonce);
  cipher.setAAD(EMAIL_CIPHER_CONTEXT);
  const ciphertext = Buffer.concat([cipher.update(code, "ascii"), cipher.final()]);
  return Buffer.concat([nonce, ciphertext, cipher.getAuthTag()]);
}

export function decryptQueuedOtp(payload: Buffer): string {
  if (!Buffer.isBuffer(payload) || payload.length <= 28) throw new Error("Invalid email OTP payload.");
  const nonce = payload.subarray(0, 12);
  const tag = payload.subarray(payload.length - 16);
  const ciphertext = payload.subarray(12, payload.length - 16);
  const key = createHmac("sha256", configuredPepper()).update(EMAIL_KEY_CONTEXT).digest();
  const decipher = createDecipheriv("aes-256-gcm", key, nonce);
  decipher.setAAD(EMAIL_CIPHER_CONTEXT);
  decipher.setAuthTag(tag);
  const code = Buffer.concat([decipher.update(ciphertext), decipher.final()]).toString("ascii");
  if (!/^[0-9]{6}$/.test(code)) throw new Error("Invalid email OTP value.");
  return code;
}

function int32(value: number): Buffer {
  const result = Buffer.alloc(4);
  result.writeInt32BE(value);
  return result;
}

export function normalizeEmail(value: string): string {
  return value.trim().toLowerCase();
}

export function normalizePhoneE164(rawValue: string): string {
  if (typeof rawValue !== "string") {
    throw badRequest("PHONE_INVALID", "Nhập số điện thoại theo dạng +84... hoặc số Việt Nam bắt đầu bằng 0.");
  }
  let normalized = rawValue.trim().replace(/[ \-.()]/g, "");
  if (normalized.startsWith("00")) normalized = "+" + normalized.slice(2);
  if (/^0[0-9]{8,10}$/.test(normalized)) normalized = "+84" + normalized.slice(1);
  if (!/^\+[1-9][0-9]{7,14}$/.test(normalized)) {
    throw badRequest("PHONE_INVALID", "Nhập số điện thoại theo dạng +84... hoặc số Việt Nam bắt đầu bằng 0.");
  }
  return normalized;
}

@Injectable()
export class AuthService {
  private readonly logger = new Logger(AuthService.name);
  private readonly deviceActivityWriteAt = new Map<string, number>();
  private lastDeviceActivityCacheCleanupAt = 0;
  private missingInvalidatedAuthTokensTableWarningLogged = false;

  constructor(private readonly db: DatabaseService) {}

  async startRegistration(request: RegistrationStartDto): Promise<Record<string, unknown>> {
    const email = normalizeEmail(request.email);
    const handle = request.handle.trim().toLowerCase();
    const displayName = request.displayName.trim();
    if (!displayName) throw badRequest("DISPLAY_NAME_REQUIRED", "Hãy nhập tên hiển thị.");
    const passwordHash = await this.passwordHash(request.password);
    const registrationId = randomUUID();
    const now = new Date();
    const expiresAt = await this.db.tx(async (client) => {
      const existing = await client.query<Row>(
        "SELECT email, handle, account_status FROM user_accounts WHERE email = $1 OR handle = $2",
        [email, handle],
      );
      if (existing.rows.some((row) => row.email === email && row.account_status !== "PENDING_EMAIL_VERIFICATION")) {
        throw conflict("EMAIL_ALREADY_REGISTERED", "Email này đã được đăng ký.");
      }
      if (existing.rows.some((row) => row.handle === handle && row.email !== email)) {
        throw conflict("HANDLE_UNAVAILABLE", "Tên người dùng đã được sử dụng.");
      }
      await this.checkPendingRegistrationRate(client, email, now);
      await client.query(
        "INSERT INTO pending_registrations (id, email, handle, display_name, password_hash, created_at, updated_at) " +
        "VALUES ($1, $2, $3, $4, $5, $6, $6)",
        [registrationId, email, handle, displayName, passwordHash, now],
      );
      return this.issuePendingRegistrationCode(client, registrationId, now);
    });
    return { registrationId, email, expiresAt: expiresAt.toISOString() };
  }

  async confirmRegistration(request: RegistrationOtpDto): Promise<Record<string, unknown>> {
    const result = await this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT * FROM pending_registrations WHERE id = $1 FOR UPDATE", [request.registrationId],
      );
      const pending = selected.rows[0];
      if (!pending) return undefined;
      const codeResult = await client.query<Row>(
        "SELECT * FROM email_verification_codes WHERE pending_registration_id = $1 " +
        "ORDER BY created_at DESC, id DESC LIMIT 1 FOR UPDATE", [request.registrationId],
      );
      const code = codeResult.rows[0];
      const now = new Date();
      const maxAttempts = this.limit("CHATAPP_MAX_VERIFICATION_CODE_ATTEMPTS", 5);
      if (!code || new Date(String(code.expires_at)).getTime() <= now.getTime() ||
          Number(code.failed_attempts) >= maxAttempts ||
          (code.consumed_at && !pending.verified_user_id)) return undefined;
      if (!constantTimeEqual(otpHash(request.code), code.code_hash as Buffer)) {
        await client.query("UPDATE email_verification_codes SET failed_attempts = failed_attempts + 1 WHERE id = $1", [code.id]);
        return undefined;
      }
      let userId = pending.verified_user_id as string | null;
      if (!userId) {
        const legacy = await client.query<Row>(
          "SELECT id, account_status FROM user_accounts WHERE email = $1 FOR UPDATE", [pending.email],
        );
        if (legacy.rowCount && legacy.rows[0].account_status !== "PENDING_EMAIL_VERIFICATION") {
          throw conflict("EMAIL_ALREADY_REGISTERED", "Email này đã được đăng ký.");
        }
        if (legacy.rowCount) {
          userId = String(legacy.rows[0].id);
          await client.query("UPDATE devices SET device_status = 'REVOKED', revoked_at = $1 WHERE user_id = $2 AND device_status = 'ACTIVE'", [now, userId]);
          await client.query("UPDATE email_verification_codes SET consumed_at = $1 WHERE user_id = $2 AND consumed_at IS NULL", [now, userId]);
          await this.cancelPending(client, userId, "EMAIL_VERIFICATION", now);
          await client.query(
            "UPDATE user_accounts SET handle = $1, display_name = $2, password_hash = $3, account_status = 'ACTIVE', updated_at = $4 WHERE id = $5",
            [pending.handle, pending.display_name, pending.password_hash, now, userId],
          );
        } else {
          userId = randomUUID();
          await client.query(
            "INSERT INTO user_accounts (id, email, handle, display_name, password_hash, account_status, created_at, updated_at) " +
            "VALUES ($1, $2, $3, $4, $5, 'ACTIVE', $6, $6)",
            [userId, pending.email, pending.handle, pending.display_name, pending.password_hash, now],
          );
        }
        await client.query(
          "UPDATE pending_registrations SET verified_user_id = $1, handle = NULL, display_name = NULL, " +
          "password_hash = NULL, updated_at = $2 WHERE id = $3", [userId, now, pending.id],
        );
      } else {
        const account = await client.query("SELECT 1 FROM user_accounts WHERE id = $1 AND account_status = 'ACTIVE'", [userId]);
        if (!account.rowCount) return undefined;
      }
      await client.query("UPDATE email_verification_codes SET consumed_at = COALESCE(consumed_at, $1) WHERE id = $2", [now, code.id]);
      const expiresAt = new Date(now.getTime() + REGISTRATION_SETUP_TTL_MS);
      const payload = `${pending.id}.${userId}.${expiresAt.getTime()}`;
      const signature = hmacSha256(hmacSha256(configuredPepper(), REGISTRATION_SETUP_CONTEXT), Buffer.from(payload)).toString("base64url");
      return { userId, setupToken: `${payload}.${signature}`, expiresAt: expiresAt.toISOString() };
    });
    if (!result) throw badRequest("EMAIL_VERIFICATION_CODE_INVALID", "Mã xác thực email không đúng hoặc đã hết hạn.");
    return result;
  }

  async resendRegistration(request: RegistrationResendDto): Promise<void> {
    const now = new Date();
    await this.db.tx(async (client) => {
      const selected = await client.query<Row>("SELECT * FROM pending_registrations WHERE id = $1 FOR UPDATE", [request.registrationId]);
      const pending = selected.rows[0];
      if (!pending) throw notFound("REGISTRATION_NOT_FOUND");
      if (pending.verified_user_id) {
        const account = await client.query("SELECT 1 FROM user_accounts WHERE id = $1 AND account_status = 'ACTIVE'", [pending.verified_user_id]);
        if (!account.rowCount) throw notFound("REGISTRATION_NOT_FOUND");
      }
      await this.checkPendingRegistrationRate(client, String(pending.email), now);
      await client.query(
        "UPDATE email_otp_outbox SET status = 'CANCELLED', encrypted_code = NULL, next_attempt_at = $1, " +
        "last_error_code = 'SUPERSEDED' WHERE email_verification_code_id IN " +
        "(SELECT id FROM email_verification_codes WHERE pending_registration_id = $2) AND status = 'PENDING'",
        [now, pending.id],
      );
      await client.query("UPDATE email_verification_codes SET consumed_at = $1 WHERE pending_registration_id = $2 AND consumed_at IS NULL", [now, pending.id]);
      await client.query("UPDATE pending_registrations SET updated_at = $1 WHERE id = $2", [now, pending.id]);
      await this.issuePendingRegistrationCode(client, String(pending.id), now);
    });
  }

  async completeRegistrationDevice(request: RegistrationDeviceDto): Promise<void> {
    const parts = request.setupToken.split(".");
    const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
    const payload = parts.slice(0, 3).join(".");
    const expected = hmacSha256(hmacSha256(configuredPepper(), REGISTRATION_SETUP_CONTEXT), Buffer.from(payload));
    const given = parts.length === 4 && /^[A-Za-z0-9_-]{43}$/.test(parts[3])
      ? Buffer.from(parts[3], "base64url") : Buffer.alloc(0);
    const expiresAt = Number(parts[2]);
    if (parts.length !== 4 || !uuid.test(parts[0]) || !uuid.test(parts[1]) ||
        !Number.isSafeInteger(expiresAt) || expiresAt <= Date.now() || !constantTimeEqual(expected, given)) {
      throw unauthorized("REGISTRATION_SETUP_EXPIRED");
    }
    const device = this.createDevice(parts[1], request.device);
    await this.db.tx(async (client) => {
      const pending = await client.query<Row>(
        "SELECT p.verified_user_id, p.completed_at, u.account_status FROM pending_registrations p " +
        "JOIN user_accounts u ON u.id = p.verified_user_id WHERE p.id = $1 FOR UPDATE OF p, u", [parts[0]],
      );
      if (!pending.rowCount || pending.rows[0].verified_user_id !== parts[1] || pending.rows[0].account_status !== "ACTIVE") {
        throw unauthorized("REGISTRATION_SETUP_EXPIRED");
      }
      if (expiresAt <= Date.now()) throw unauthorized("REGISTRATION_SETUP_EXPIRED");
      const existing = await client.query<Row>("SELECT * FROM devices WHERE user_id = $1 FOR UPDATE", [parts[1]]);
      const same = existing.rows.find((row) => row.id === device.id && row.device_status === "ACTIVE" &&
        row.fingerprint === device.fingerprint && Number(row.key_version) === device.keyVersion &&
        constantTimeEqual(row.agreement_public_key as Buffer, device.agreementPublicKey) &&
        constantTimeEqual(row.signing_public_key as Buffer, device.signingPublicKey));
      if (pending.rows[0].completed_at || existing.rows.some((row) => row.device_status !== "REVOKED")) {
        if (!same) throw conflict("REGISTRATION_DEVICE_ALREADY_SET", "Thiết bị đầu tiên đã được đăng ký.");
      } else {
        await this.insertDevice(client, device, new Date());
      }
      await client.query("UPDATE pending_registrations SET completed_at = COALESCE(completed_at, now()), updated_at = now() WHERE id = $1", [parts[0]]);
    });
  }

  private async checkPendingRegistrationRate(client: SqlClient, email: string, now: Date): Promise<void> {
    await client.query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", ["registration-email|" + email]);
    const count = await client.query<{ count: string }>(
      "SELECT count(*)::text AS count FROM email_verification_codes c JOIN pending_registrations p " +
      "ON p.id = c.pending_registration_id WHERE p.email = $1 AND c.created_at > $2",
      [email, new Date(now.getTime() - 60 * 60 * 1000)],
    );
    if (Number(count.rows[0].count) >= this.limit("CHATAPP_MAX_EMAIL_VERIFICATION_REQUESTS_PER_HOUR", 5)) {
      throw tooManyRequests("EMAIL_VERIFICATION_RATE_LIMITED", "Bạn đã yêu cầu quá nhiều mã. Hãy thử lại sau.");
    }
  }

  private async issuePendingRegistrationCode(client: SqlClient, registrationId: string, now: Date): Promise<Date> {
    const codeId = randomUUID();
    const code = makeOtp();
    const previous = await client.query<{ created_at: Date }>(
      "SELECT created_at FROM email_verification_codes WHERE pending_registration_id = $1 ORDER BY created_at DESC LIMIT 1",
      [registrationId],
    );
    const createdAt = new Date(Math.max(now.getTime(), (previous.rows[0]?.created_at?.getTime() ?? 0) + 1));
    const expiresAt = new Date(createdAt.getTime() + this.ttl("CHATAPP_EMAIL_VERIFICATION_TTL_MINUTES", 10) * 60000);
    await client.query(
      "INSERT INTO email_verification_codes (id, pending_registration_id, code_hash, expires_at, created_at) VALUES ($1, $2, $3, $4, $5)",
      [codeId, registrationId, otpHash(code), expiresAt, createdAt],
    );
    await this.enqueueEmail(client, null, "EMAIL_VERIFICATION", codeId, code, createdAt);
    return expiresAt;
  }

  async register(request: RegisterDto): Promise<Record<string, unknown>> {
    const email = normalizeEmail(request.email);
    const handle = request.handle.trim().toLowerCase();
    const displayName = request.displayName.trim();
    if (!displayName) throw badRequest("DISPLAY_NAME_REQUIRED", "A display name is required.");
    const userId = randomUUID();
    const now = new Date();
    const passwordHash = await this.passwordHash(request.password);
    const device = this.createDevice(userId, request.device);
    const codeId = randomUUID();
    const rawCode = makeOtp();
    const expiresAt = new Date(now.getTime() + this.ttl("CHATAPP_EMAIL_VERIFICATION_TTL_MINUTES", 10) * 60000);

    await this.db.tx(async (client) => {
      const byEmail = await client.query("SELECT 1 FROM user_accounts WHERE email = $1", [email]);
      if (byEmail.rowCount) throw conflict("EMAIL_ALREADY_REGISTERED", "This email is already registered.");
      const byHandle = await client.query("SELECT 1 FROM user_accounts WHERE handle = $1", [handle]);
      if (byHandle.rowCount) throw conflict("HANDLE_UNAVAILABLE", "This username is unavailable.");
      const deviceExists = await client.query("SELECT 1 FROM devices WHERE id = $1", [device.id]);
      if (deviceExists.rowCount) throw conflict("DEVICE_ALREADY_REGISTERED", "This device is already registered.");

      await client.query(
        "INSERT INTO user_accounts (id, email, handle, display_name, password_hash, account_status, created_at, updated_at) " +
        "VALUES ($1, $2, $3, $4, $5, 'PENDING_EMAIL_VERIFICATION', $6, $6)",
        [userId, email, handle, displayName, passwordHash, now],
      );
      await this.insertDevice(client, device, now);
      await client.query(
        "INSERT INTO email_verification_codes (id, user_id, code_hash, expires_at, created_at) VALUES ($1, $2, $3, $4, $5)",
        [codeId, userId, otpHash(rawCode), expiresAt, now],
      );
      await this.enqueueEmail(client, userId, "EMAIL_VERIFICATION", codeId, rawCode, now);
    });
    return { email, expiresAt: expiresAt.toISOString() };
  }

  async login(request: LoginDto): Promise<Record<string, unknown>> {
    const identifier = request.identifier.trim();
    const attemptId = randomUUID();
    this.logAuthEvent("log", "AUTH_LOGIN_STARTED", attemptId, {
      identifierType: identifier.includes("@") ? "email" : "phone",
      deviceIdProvided: Boolean(request.deviceId),
      deviceProofProvided: Boolean(request.deviceProofNonce && request.deviceProofSignature),
    });
    const accountResult = identifier.includes("@")
      ? await this.db.query<Row>(
          "SELECT id, password_hash, account_status FROM user_accounts WHERE email = $1",
          [normalizeEmail(identifier)],
        )
      : await this.findByPhoneForLogin(identifier);
    const account = accountResult.rows[0];
    if (!account || !(await this.passwordMatches(request.password, String(account.password_hash)))) {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "credentials",
        reason: "credential_rejected",
      });
      throw this.invalidCredentials();
    }
    if (account.account_status === "PENDING_EMAIL_VERIFICATION") {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "account_status",
        reason: "email_verification_required",
      });
      throw new DomainError(403, "EMAIL_VERIFICATION_REQUIRED", "Hãy xác thực email bằng OTP trước khi đăng nhập.");
    }
    if (account.account_status !== "ACTIVE") {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "account_status",
        reason: "account_inactive",
      });
      throw this.invalidCredentials();
    }

    const userId = String(account.id);
    const now = new Date();
    let deviceId: string | undefined;
    let deviceSwitch: { requestId: string; token: string; expiresAt: Date } | undefined;
    let mfaChallenge: { challengeId: string; token: string; expiresAt: Date } | undefined;
    let mfaChallengeReason: string | undefined;
    await this.db.tx(async (client) => {
      await client.query("SELECT id FROM user_accounts WHERE id = $1 FOR UPDATE", [userId]);
      const credentialResult = await client.query<Row>(
        "SELECT status FROM user_totp_credentials WHERE user_id = $1 FOR SHARE",
        [userId],
      );
      const mfaEnabled = credentialResult.rows[0]?.status === "ENABLED";
      const deviceResult = await client.query<Row>("SELECT * FROM devices WHERE id = $1 FOR UPDATE", [request.deviceId]);
      const existing = deviceResult.rows[0];
      if (existing) {
        const existingDeviceStatus = String(existing.device_status);
        if (String(existing.user_id) !== userId) {
          this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
            stage: "device_lookup",
            reason: "device_owner_mismatch",
            deviceRef: this.logReference(String(existing.id)),
            deviceStatus: this.safeDeviceStatus(existingDeviceStatus),
          });
          throw this.deviceIdentityConflict();
        }
        if (!["ACTIVE", "PENDING_SYNC"].includes(existingDeviceStatus)) {
          this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
            stage: "device_lookup",
            reason: "device_status_rejected",
            deviceRef: this.logReference(String(existing.id)),
            deviceStatus: this.safeDeviceStatus(existingDeviceStatus),
          });
          if (existingDeviceStatus === "REVOKED") throw this.deviceIdentityConflict();
          throw this.invalidCredentials();
        }
        if (request.device &&
            (request.device.deviceId !== String(existing.id) ||
             !constantTimeEqual(Buffer.from(request.device.fingerprint), Buffer.from(String(existing.fingerprint))))) {
          this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
            stage: "device_registration",
            reason: request.device.deviceId !== String(existing.id) ? "device_id_mismatch" : "device_fingerprint_mismatch",
            deviceRef: this.logReference(String(existing.id)),
          });
          throw this.deviceIdentityConflict();
        }
        deviceId = String(existing.id);
        await client.query("UPDATE devices SET last_seen_at = $1 WHERE id = $2", [now, deviceId]);
        if (mfaEnabled && existing.device_status === "PENDING_SYNC") {
          mfaChallengeReason = "pending_device";
          mfaChallenge = await this.createLoginTotpChallenge(
            client, userId, deviceId, String(existing.fingerprint), undefined, now, attemptId,
          );
          return;
        }
        if (existing.device_status === "ACTIVE") {
          await this.consumeDeviceLoginProof(client, existing, request, now, attemptId);
        } else {
          deviceSwitch = await this.createOrRotateDeviceSwitch(client, userId, deviceId, now);
        }
      } else {
        const registration = request.device;
        if (!registration || registration.deviceId !== request.deviceId) {
          this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
            stage: "device_registration",
            reason: "device_registration_missing_or_mismatched",
          });
          throw this.invalidCredentials();
        }
        const fingerprintUsed = await client.query("SELECT 1 FROM devices WHERE fingerprint = $1", [registration.fingerprint]);
        if (fingerprintUsed.rowCount) {
          this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
            stage: "device_registration",
            reason: "device_fingerprint_already_registered",
          });
          throw this.invalidCredentials();
        }
        const device = this.createDevice(userId, registration);
        if (mfaEnabled) {
          mfaChallengeReason = "new_device";
          mfaChallenge = await this.createLoginTotpChallenge(
            client, userId, device.id, device.fingerprint, registration, now, attemptId,
          );
          return;
        }
        await this.insertDevice(client, device, now, "PENDING_SYNC");
        deviceId = device.id;
        deviceSwitch = await this.createOrRotateDeviceSwitch(client, userId, deviceId, now);
      }
    });
    if (mfaChallenge) {
      this.logAuthEvent("log", "AUTH_LOGIN_MFA_REQUIRED", attemptId, {
        reason: mfaChallengeReason ?? "mfa_enabled",
        challengeRef: this.logReference(mfaChallenge.challengeId),
      });
      return {
        status: "MFA_REQUIRED",
        challengeToken: mfaChallenge.token,
        expiresAt: mfaChallenge.expiresAt.toISOString(),
      };
    }
    if (deviceSwitch) {
      this.logAuthEvent("warn", "AUTH_LOGIN_BLOCKED", attemptId, {
        reason: "device_switch_approval_required",
        deviceRef: deviceId ? this.logReference(deviceId) : undefined,
      });
      return {
        status: "DEVICE_SWITCH_REQUIRED",
        deviceSwitchToken: deviceSwitch.token,
        userId,
        deviceId,
        expiresAt: deviceSwitch.expiresAt.toISOString(),
      };
    }
    const session = await this.issueSession(userId, deviceId!, now);
    this.logAuthEvent("log", "AUTH_LOGIN_SUCCEEDED", attemptId, {
      accountRef: this.logReference(userId),
      deviceRef: this.logReference(deviceId!),
    });
    return session;
  }

  async verifyLoginTotp(request: TotpLoginVerifyDto): Promise<Record<string, unknown>> {
    const attemptId = randomUUID();
    if (typeof request.code !== "string" || !/^[0-9]{6}$/.test(request.code)) {
      this.logAuthEvent("warn", "AUTH_LOGIN_MFA_REJECTED", attemptId, {
        reason: "verification_code_invalid",
      });
      throw badRequest("TOTP_CODE_INVALID", "Mã xác minh không hợp lệ.");
    }
    const now = new Date();
    let verified = false;
    let rejectionReason = "challenge_not_found";
    let challengeId: string | undefined;
    let deviceSwitch: { requestId: string; token: string; expiresAt: Date } | undefined;
    await this.db.tx(async (client) => {
      const selectedChallenge = await client.query<Row>(
        "SELECT * FROM login_totp_challenges WHERE token_hash = $1 FOR UPDATE",
        [hashToken(request.challengeToken)],
      );
      const challenge = selectedChallenge.rows[0];
      if (!challenge) return;
      challengeId = String(challenge.id);
      if (challenge.consumed_at) {
        rejectionReason = "challenge_consumed";
        return;
      }
      if (new Date(String(challenge.expires_at)).getTime() <= now.getTime()) {
        rejectionReason = "challenge_expired";
        return;
      }
      if (Number(challenge.failed_attempts) >= this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5)) {
        rejectionReason = "attempt_limit_reached";
        return;
      }
      const userId = String(challenge.user_id);
      const credentialResult = await client.query<Row>(
        "SELECT * FROM user_totp_credentials WHERE user_id = $1 AND status = 'ENABLED' FOR UPDATE",
        [userId],
      );
      const credential = credentialResult.rows[0];
      if (!credential) {
        rejectionReason = "totp_credential_not_enabled";
        await client.query("UPDATE login_totp_challenges SET consumed_at = $1 WHERE id = $2", [now, challenge.id]);
        return;
      }
      const secret = decryptTotpSecret(
        userId,
        credential.secret_nonce as Buffer,
        credential.encrypted_secret as Buffer,
      );
      const acceptedStep = verifyTotpCode(
        secret,
        request.code,
        now,
        credential.last_accepted_time_step == null ? -1 : Number(credential.last_accepted_time_step),
      );
      if (acceptedStep === undefined) {
        rejectionReason = "code_invalid_or_already_used";
        await client.query(
          "UPDATE login_totp_challenges SET failed_attempts = failed_attempts + 1, " +
          "consumed_at = CASE WHEN failed_attempts + 1 >= $1 THEN $2 ELSE consumed_at END WHERE id = $3",
          [this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5), now, challenge.id],
        );
        return;
      }
      await client.query(
        "UPDATE user_totp_credentials SET last_accepted_time_step = $1, failed_attempts = 0 WHERE user_id = $2",
        [acceptedStep, userId],
      );
      await client.query("UPDATE login_totp_challenges SET consumed_at = $1 WHERE id = $2", [now, challenge.id]);
      const registrationValue = challenge.device_registration as Record<string, unknown> | null;
      if (registrationValue) {
        const registration = registrationValue as unknown as DeviceRegistrationDto;
        const device = this.createDevice(userId, registration);
        const duplicate = await client.query(
          "SELECT 1 FROM devices WHERE id = $1 OR fingerprint = $2 FOR UPDATE",
          [device.id, device.fingerprint],
        );
        if (duplicate.rowCount) {
          this.logAuthEvent("warn", "AUTH_LOGIN_MFA_REJECTED", attemptId, {
            reason: "device_already_registered",
            challengeRef: this.logReference(challengeId),
          });
          throw this.invalidCredentials();
        }
        await this.insertDevice(client, device, now, "PENDING_SYNC", now);
        deviceSwitch = await this.createOrRotateDeviceSwitch(client, userId, device.id, now);
      } else {
        const updated = await client.query(
          "UPDATE devices SET mfa_verified_at = $1 WHERE id = $2 AND user_id = $3 " +
          "AND device_status = 'PENDING_SYNC' RETURNING id",
          [now, challenge.device_id, userId],
        );
        if (!updated.rowCount) {
          this.logAuthEvent("warn", "AUTH_LOGIN_MFA_REJECTED", attemptId, {
            reason: "pending_device_not_found",
            challengeRef: this.logReference(challengeId),
          });
          throw this.invalidCredentials();
        }
        deviceSwitch = await this.createOrRotateDeviceSwitch(client, userId, String(challenge.device_id), now);
      }
      verified = true;
    });
    if (!verified) {
      this.logAuthEvent("warn", "AUTH_LOGIN_MFA_REJECTED", attemptId, {
        reason: rejectionReason,
        challengeRef: challengeId ? this.logReference(challengeId) : undefined,
      });
      throw badRequest("TOTP_CODE_INVALID", "Mã không đúng hoặc đã hết hạn. Hãy thử mã mới nhất.");
    }
    this.logAuthEvent("log", "AUTH_LOGIN_MFA_VERIFIED", attemptId, {
      method: "totp",
      challengeRef: challengeId ? this.logReference(challengeId) : undefined,
      nextStep: "device_switch_approval",
    });
    if (!deviceSwitch) throw this.invalidCredentials();
    return {
      status: "DEVICE_SWITCH_REQUIRED",
      deviceSwitchToken: deviceSwitch.token,
      expiresAt: deviceSwitch.expiresAt.toISOString(),
    };
  }

  private async wasTokenInvalidatedByAccountReset(
    findToken: (tokenHash: Buffer) => Promise<{ rowCount: number | null }>,
    tokenHash: Buffer,
  ): Promise<boolean> {
    try {
      const result = await findToken(tokenHash);
      return Boolean(result.rowCount);
    } catch (error) {
      if ((error as { code?: string } | null)?.code !== "42P01") throw error;
      if (!this.missingInvalidatedAuthTokensTableWarningLogged) {
        this.missingInvalidatedAuthTokensTableWarningLogged = true;
        this.logger.warn(
          "invalidated_auth_tokens is missing; treating inactive tokens as unauthenticated until the schema migration is applied.",
        );
      }
      return false;
    }
  }

  async refresh(request: RefreshDto): Promise<Record<string, unknown>> {
    const now = new Date();
    const accessToken = newOpaqueToken();
    const refreshToken = newOpaqueToken();
    const accessExpiresAt = new Date(now.getTime() + ACCESS_TOKEN_TTL_MS);
    const refreshExpiresAt = new Date(now.getTime() + REFRESH_TOKEN_TTL_MS);
    let identity: { userId: string; deviceId: string } | undefined;
    await this.db.tx(async (client) => {
      const refreshTokenHash = hashToken(request.refreshToken);
      const selected = await client.query<Row>(
        "SELECT * FROM auth_sessions WHERE refresh_token_hash = $1 FOR UPDATE",
        [refreshTokenHash],
      );
      const session = selected.rows[0];
      if (!session || session.revoked_at || new Date(String(session.refresh_expires_at)).getTime() <= now.getTime()) {
        if (await this.wasTokenInvalidatedByAccountReset(
          (tokenHash) => client.query(
            "SELECT 1 FROM invalidated_auth_tokens WHERE token_hash = $1 LIMIT 1",
            [tokenHash],
          ),
          refreshTokenHash,
        )) {
          throw unauthorized("ACCOUNT_DATA_RESET");
        }
        throw unauthorized("REFRESH_TOKEN_INVALID");
      }
      if (!(await this.activeSessionOwner(client, session))) {
        const device = await client.query<{ device_status: string }>(
          "SELECT device_status FROM devices WHERE id = $1 AND user_id = $2",
          [session.device_id, session.user_id],
        );
        if (device.rows[0]?.device_status === "REVOKED") throw unauthorized("DEVICE_SWITCHED");
        throw unauthorized("REFRESH_TOKEN_INVALID");
      }
      await client.query(
        "UPDATE auth_sessions SET access_token_hash = $1, refresh_token_hash = $2, access_expires_at = $3, " +
        "refresh_expires_at = $4, rotated_at = $5 WHERE id = $6",
        [hashToken(accessToken), hashToken(refreshToken), accessExpiresAt, refreshExpiresAt, now, session.id],
      );
      await client.query("UPDATE devices SET last_seen_at = $1 WHERE id = $2", [now, session.device_id]);
      identity = { userId: String(session.user_id), deviceId: String(session.device_id) };
    });
    return {
      userId: identity!.userId,
      deviceId: identity!.deviceId,
      accessToken,
      accessTokenExpiresAt: accessExpiresAt.toISOString(),
      refreshToken,
      refreshTokenExpiresAt: refreshExpiresAt.toISOString(),
    };
  }

  async deviceSwitchStatus(actor: AuthenticatedActor): Promise<Record<string, unknown>> {
    const requestId = this.requireDeviceSwitchActor(actor);
    const result = await this.db.query<Row>(
      "SELECT r.id, r.status, r.expires_at, r.target_device_id, r.source_device_id, r.source_password_verified_at, " +
      "r.account_key_confirmed_at, d.key_version AS source_key_version, d.fingerprint AS source_fingerprint, " +
      "d.agreement_public_key AS source_agreement_public_key, d.signing_public_key AS source_signing_public_key, " +
      "d.public_key_signature AS source_public_key_signature, u.account_ecdh_public_key, " +
      "u.account_ecdh_key_version FROM device_switch_requests r " +
      "JOIN devices d ON d.id = r.source_device_id AND d.user_id = r.user_id " +
      "JOIN user_accounts u ON u.id = r.user_id WHERE r.id = $1 AND r.user_id = $2 " +
      "AND r.target_device_id = $3 AND r.status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY', 'REJECTED')",
      [requestId, actor.userId, actor.deviceId],
    );
    const row = result.rows[0];
    if (!row) throw unauthorized("DEVICE_SWITCH_REQUEST_EXPIRED");
    if (new Date(String(row.expires_at)).getTime() <= Date.now()) {
      await this.db.query(
        "UPDATE device_switch_requests SET status = 'EXPIRED', transfer_token_hash = NULL, " +
        "transfer_token_expires_at = NULL WHERE id = $1 AND status IN " +
        "('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY')",
        [requestId],
      );
      throw unauthorized("DEVICE_SWITCH_REQUEST_EXPIRED");
    }
    const sourceDeviceId = String(row.source_device_id);
    const source = {
      deviceId: sourceDeviceId,
      userId: actor.userId,
      keyVersion: Number(row.source_key_version),
      fingerprint: String(row.source_fingerprint),
      agreementPublicKey: Buffer.from(row.source_agreement_public_key as Buffer).toString("base64url"),
      signingPublicKey: Buffer.from(row.source_signing_public_key as Buffer).toString("base64url"),
      publicKeySignature: Buffer.from(row.source_public_key_signature as Buffer).toString("base64url"),
    };
    return {
      status: String(row.status),
      requestId: String(row.id),
      userId: actor.userId,
      deviceId: actor.deviceId,
      sourceDevice: source,
      accountPublicKey: row.account_ecdh_public_key
        ? Buffer.from(row.account_ecdh_public_key as Buffer).toString("base64url") : null,
      accountKeyVersion: row.account_ecdh_key_version == null ? null : Number(row.account_ecdh_key_version),
      accountKeyConfirmed: row.account_key_confirmed_at != null,
      sourceApproved: row.source_password_verified_at != null &&
        Date.now() - new Date(String(row.source_password_verified_at)).getTime() <= 60 * 60_000,
    };
  }

  async registerAccountEcdhKey(
    actor: AuthenticatedActor,
    request: AccountEcdhKeyDto,
  ): Promise<Record<string, unknown>> {
    const publicKey = decodeBase64Url(request.publicKey, 512, "publicKey");
    const deviceSignature = decodeBase64Url(request.deviceSignature, 256, "deviceSignature");
    let publicKeyObject: ReturnType<typeof createPublicKey>;
    try {
      publicKeyObject = createPublicKey({ key: publicKey, format: "der", type: "spki" });
    } catch {
      throw badRequest("ACCOUNT_ECDH_PUBLIC_KEY_INVALID", "The account public key is invalid.");
    }
    if (publicKeyObject.asymmetricKeyType !== "ec" ||
        publicKeyObject.asymmetricKeyDetails?.namedCurve !== "prime256v1") {
      throw badRequest("ACCOUNT_ECDH_PUBLIC_KEY_INVALID", "The account public key must use P-256.");
    }

    const payload = accountEcdhKeyPayload(actor.userId, request.keyVersion, request.publicKey);
    await this.db.tx(async (client) => {
      const account = await client.query<Row>(
        "SELECT account_ecdh_public_key, account_ecdh_key_version FROM user_accounts WHERE id = $1 FOR UPDATE",
        [actor.userId],
      );
      const device = await client.query<Row>(
        "SELECT signing_public_key FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'ACTIVE'",
        [actor.deviceId, actor.userId],
      );
      if (!account.rowCount || !device.rowCount) throw unauthorized();
      let signer;
      try {
        signer = createPublicKey({
          key: device.rows[0].signing_public_key as Buffer,
          format: "der",
          type: "spki",
        });
      } catch {
        throw forbidden("ACCOUNT_ECDH_SIGNER_INVALID");
      }
      if (!verifySignature("sha256", payload, signer, deviceSignature)) {
        throw forbidden("ACCOUNT_ECDH_SIGNATURE_INVALID");
      }
      const storedPublicKey = account.rows[0].account_ecdh_public_key as Buffer | null;
      if (storedPublicKey) {
        if (!constantTimeEqual(storedPublicKey, publicKey) ||
            Number(account.rows[0].account_ecdh_key_version) !== request.keyVersion) {
          throw conflict("ACCOUNT_ECDH_KEY_ALREADY_REGISTERED", "An account ECDH key is already registered.");
        }
        return;
      }
      await client.query(
        "UPDATE user_accounts SET account_ecdh_public_key = $1, account_ecdh_key_version = $2, " +
        "account_ecdh_signature = $3, account_ecdh_signing_public_key = $4, " +
        "account_ecdh_signer_device_id = $5, updated_at = now() WHERE id = $6",
        [publicKey, request.keyVersion, deviceSignature, device.rows[0].signing_public_key,
          actor.deviceId, actor.userId],
      );
    });
    return { keyVersion: request.keyVersion, registered: true };
  }

  async reauthenticateDeviceSwitch(
    _actor: AuthenticatedActor,
    _request: DeviceSwitchReauthDto,
  ): Promise<Record<string, unknown>> {
    // Password-only approval cannot bypass the new OTP requirement.
    throw conflict("DEVICE_SWITCH_OTP_REQUIRED", "Hãy xác thực OTP để chuyển thiết bị.");
  }

  async startDeviceSwitchQr(actor: AuthenticatedActor): Promise<Record<string, unknown>> {
    if (actor.switchRequestId) throw forbidden("DEVICE_SWITCH_SOURCE_REQUIRED");
    const now = new Date();
    const expiresAt = new Date(now.getTime() + 10 * 60_000);
    const challengeId = randomUUID();
    const method = await this.db.tx(async (client) => {
      const account = await client.query<Row>(
        "SELECT id FROM user_accounts WHERE id = $1 AND account_status = 'ACTIVE' FOR UPDATE", [actor.userId],
      );
      if (!account.rowCount) throw unauthorized();
      const recent = await client.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM device_switch_qr_challenges WHERE user_id = $1 AND created_at > $2",
        [actor.userId, new Date(now.getTime() - 60 * 60_000)],
      );
      if (Number(recent.rows[0].count) >= 10) {
        throw tooManyRequests("DEVICE_SWITCH_OTP_RATE_LIMITED", "Bạn đã thử quá nhiều lần. Hãy thử lại sau.");
      }
      const enabled = await client.query(
        "SELECT 1 FROM user_totp_credentials WHERE user_id = $1 AND status = 'ENABLED'", [actor.userId],
      );
      const selectedMethod = enabled.rowCount ? "TOTP" : "EMAIL";
      if (selectedMethod === "EMAIL") {
        const emails = await client.query<{ count: string }>(
          "SELECT count(*)::text AS count FROM device_switch_qr_challenges " +
          "WHERE user_id = $1 AND method = 'EMAIL' AND created_at > $2",
          [actor.userId, new Date(now.getTime() - 60 * 60_000)],
        );
        if (Number(emails.rows[0].count) >= 5) {
          throw tooManyRequests("DEVICE_SWITCH_OTP_RATE_LIMITED", "Bạn đã yêu cầu quá nhiều mã. Hãy thử lại sau.");
        }
      }
      const previous = await client.query<{ target_request_id: string | null; email_code_id: string | null }>(
        "UPDATE device_switch_qr_challenges SET cancelled_at = $1, encrypted_key_envelope = NULL " +
        "WHERE user_id = $2 AND source_device_id = $3 AND cancelled_at IS NULL " +
        "RETURNING target_request_id,email_code_id",
        [now, actor.userId, actor.deviceId],
      );
      const previousRequests = previous.rows.flatMap((row) => row.target_request_id ? [row.target_request_id] : []);
      const previousCodes = previous.rows.flatMap((row) => row.email_code_id ? [row.email_code_id] : []);
      if (previousRequests.length) await client.query(
        "UPDATE device_switch_requests SET status='REJECTED' WHERE id=ANY($1::uuid[]) " +
        "AND status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY')", [previousRequests],
      );
      if (previousCodes.length) await client.query(
        "UPDATE email_verification_codes SET consumed_at=coalesce(consumed_at,$1) WHERE id=ANY($2::uuid[])",
        [now, previousCodes],
      );
      await this.cancelPending(client, actor.userId, "DEVICE_SWITCH", now);
      let codeId: string | null = null;
      if (selectedMethod === "EMAIL") {
        codeId = randomUUID();
        const code = makeOtp();
        await client.query(
          "INSERT INTO email_verification_codes (id, user_id, code_hash, expires_at, created_at) VALUES ($1, $2, $3, $4, $5)",
          [codeId, actor.userId, otpHash(code), expiresAt, now],
        );
        await this.enqueueEmail(client, actor.userId, "DEVICE_SWITCH", codeId, code, now);
      }
      await client.query(
        "INSERT INTO device_switch_qr_challenges " +
        "(id, user_id, source_device_id, source_session_id, method, email_code_id, created_at, expires_at) " +
        "VALUES ($1,$2,$3,$4,$5,$6,$7,$8)",
        [challengeId, actor.userId, actor.deviceId, actor.sessionId, selectedMethod, codeId, now, expiresAt],
      );
      return selectedMethod;
    });
    return { challengeId, method, expiresAt: expiresAt.toISOString() };
  }

  async verifyDeviceSwitchQr(actor: AuthenticatedActor, request: DeviceSwitchQrVerifyDto): Promise<void> {
    if (actor.switchRequestId) throw forbidden("DEVICE_SWITCH_SOURCE_REQUIRED");
    const now = new Date();
    const outcome = await this.db.tx(async (client) => {
      const result = await client.query<Row>(
        "SELECT * FROM device_switch_qr_challenges WHERE id=$1 AND user_id=$2 " +
        "AND source_device_id=$3 AND source_session_id=$4 FOR UPDATE",
        [request.challengeId, actor.userId, actor.deviceId, actor.sessionId],
      );
      const challenge = result.rows[0];
      if (!challenge || challenge.cancelled_at || challenge.verified_at ||
          new Date(String(challenge.expires_at)).getTime() <= now.getTime() || Number(challenge.failed_attempts) >= 5) {
        return "EXPIRED";
      }
      const totpResult = await client.query<Row>(
        "SELECT * FROM user_totp_credentials WHERE user_id=$1 AND status='ENABLED' FOR UPDATE", [actor.userId],
      );
      const credential = totpResult.rows[0];
      let valid = false;
      if (challenge.method === "TOTP" && credential) {
        let attempts = Number(credential.failed_attempts);
        const lastFailed = credential.last_failed_at == null ? 0 : new Date(String(credential.last_failed_at)).getTime();
        if (attempts >= this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5) && now.getTime() - lastFailed < 15 * 60_000) {
          return "LOCKED";
        }
        if (attempts >= this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5)) attempts = 0;
        const secret = decryptTotpSecret(actor.userId, credential.secret_nonce as Buffer, credential.encrypted_secret as Buffer);
        const step = verifyTotpCode(secret, request.code, now,
          credential.last_accepted_time_step == null ? -1 : Number(credential.last_accepted_time_step));
        if (step === undefined) {
          await client.query("UPDATE user_totp_credentials SET failed_attempts=$1,last_failed_at=$2 WHERE user_id=$3",
            [attempts + 1, now, actor.userId]);
        } else {
          await client.query("UPDATE user_totp_credentials SET last_accepted_time_step=$1,failed_attempts=0,last_failed_at=NULL WHERE user_id=$2",
            [step, actor.userId]);
          valid = true;
        }
      } else if (challenge.method === "EMAIL" && !credential) {
        const codes = await client.query<Row>(
          "SELECT * FROM email_verification_codes WHERE id=$1 AND user_id=$2 FOR UPDATE",
          [challenge.email_code_id, actor.userId],
        );
        const code = codes.rows[0];
        if (code && !code.consumed_at && new Date(String(code.expires_at)).getTime() > now.getTime()
            && Number(code.failed_attempts) < 5) {
          valid = constantTimeEqual(otpHash(request.code), code.code_hash as Buffer);
          await client.query(
            "UPDATE email_verification_codes SET failed_attempts=failed_attempts+$1, " +
            "consumed_at=CASE WHEN $2 OR failed_attempts+1 >= 5 THEN $3 ELSE consumed_at END WHERE id=$4",
            [valid ? 0 : 1, valid, now, code.id],
          );
        }
      }
      if (!valid) {
        await client.query("UPDATE device_switch_qr_challenges SET failed_attempts=failed_attempts+1 WHERE id=$1", [challenge.id]);
        return "INVALID";
      }
      await client.query("UPDATE device_switch_qr_challenges SET verified_at=$1 WHERE id=$2", [now, challenge.id]);
      return "OK";
    });
    if (outcome === "LOCKED") throw tooManyRequests("TOTP_VERIFICATION_RATE_LIMITED", "Hãy thử lại sau 15 phút.");
    if (outcome === "INVALID") throw badRequest("DEVICE_SWITCH_OTP_INVALID", "Mã xác thực không đúng hoặc đã hết hạn.");
    if (outcome !== "OK") throw conflict("DEVICE_SWITCH_QR_EXPIRED", "Mã xác thực đã hết hạn. Hãy bắt đầu lại.");
  }

  async registerDeviceSwitchQr(actor: AuthenticatedActor, request: DeviceSwitchQrRegisterDto): Promise<Record<string, unknown>> {
    if (actor.switchRequestId) throw forbidden("DEVICE_SWITCH_SOURCE_REQUIRED");
    const tokenHash = hashToken(request.token);
    const result = await this.db.query<Row>(
      "UPDATE device_switch_qr_challenges SET pairing_token_hash=coalesce(pairing_token_hash,$1) " +
      "WHERE id=$2 AND user_id=$3 AND source_device_id=$4 AND source_session_id=$5 " +
      "AND verified_at IS NOT NULL AND cancelled_at IS NULL AND expires_at > now() " +
      "AND target_request_id IS NULL AND (pairing_token_hash IS NULL OR pairing_token_hash=$1) RETURNING expires_at",
      [tokenHash, request.challengeId, actor.userId, actor.deviceId, actor.sessionId],
    );
    if (!result.rowCount) throw conflict("DEVICE_SWITCH_QR_EXPIRED", "Mã QR đã hết hạn. Hãy bắt đầu lại.");
    return { expiresAt: new Date(String(result.rows[0].expires_at)).toISOString() };
  }

  async claimDeviceSwitchQr(actor: AuthenticatedActor, token: string): Promise<void> {
    const requestId = this.requireDeviceSwitchActor(actor);
    await this.db.tx(async (client) => {
      const result = await client.query<Row>(
        "SELECT q.id, q.target_request_id, q.source_device_id FROM device_switch_qr_challenges q " +
        "JOIN auth_sessions s ON s.id=q.source_session_id AND s.revoked_at IS NULL AND s.refresh_expires_at>now() " +
        "JOIN devices d ON d.id=q.source_device_id AND d.user_id=q.user_id AND d.device_status='ACTIVE' " +
        "WHERE q.pairing_token_hash=$1 AND q.user_id=$2 AND q.verified_at IS NOT NULL " +
        "AND q.cancelled_at IS NULL AND q.expires_at>now() FOR UPDATE OF q",
        [hashToken(token), actor.userId],
      );
      const challenge = result.rows[0];
      if (!challenge || (challenge.target_request_id && String(challenge.target_request_id) !== requestId)) {
        throw conflict("DEVICE_SWITCH_QR_INVALID", "Mã QR không hợp lệ hoặc đã hết hạn.");
      }
      const pending = await client.query(
        "SELECT id FROM device_switch_requests WHERE id=$1 AND user_id=$2 AND source_device_id=$3 " +
        "AND target_device_id=$4 AND expires_at>now() " +
        "AND status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY') FOR UPDATE",
        [requestId, actor.userId, challenge.source_device_id, actor.deviceId],
      );
      if (!pending.rowCount) throw conflict("DEVICE_SWITCH_QR_INVALID", "Mã QR không hợp lệ hoặc đã hết hạn.");
      await client.query("UPDATE device_switch_qr_challenges SET target_request_id=$1 WHERE id=$2", [requestId, challenge.id]);
      await client.query("UPDATE device_switch_requests SET source_password_verified_at=now() WHERE id=$1", [requestId]);
    });
  }

  async sourceDeviceSwitchQrStatus(actor: AuthenticatedActor, challengeId: string): Promise<Record<string, unknown>> {
    if (actor.switchRequestId) throw forbidden("DEVICE_SWITCH_SOURCE_REQUIRED");
    const result = await this.db.query<Row>(
      "SELECT q.target_request_id, q.encrypted_key_envelope, " +
      "(q.target_request_id IS NOT NULL AND (r.status NOT IN " +
      "('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY') OR r.expires_at<=now())) AS target_unavailable " +
      "FROM device_switch_qr_challenges q LEFT JOIN device_switch_requests r ON r.id=q.target_request_id " +
      "WHERE q.id=$1 AND q.user_id=$2 AND q.source_device_id=$3 AND q.source_session_id=$4 " +
      "AND q.verified_at IS NOT NULL AND q.pairing_token_hash IS NOT NULL " +
      "AND q.cancelled_at IS NULL AND (q.expires_at>now() OR r.account_key_confirmed_at IS NOT NULL)",
      [challengeId, actor.userId, actor.deviceId, actor.sessionId],
    );
    if (!result.rowCount) throw conflict("DEVICE_SWITCH_QR_EXPIRED", "Mã QR đã hết hạn. Hãy bắt đầu lại.");
    return { requestId: result.rows[0].target_request_id, envelopeReady: result.rows[0].encrypted_key_envelope != null,
      targetUnavailable: result.rows[0].target_unavailable === true };
  }

  async submitDeviceSwitchQrEnvelope(actor: AuthenticatedActor, request: DeviceSwitchQrEnvelopeDto): Promise<void> {
    if (actor.switchRequestId) throw forbidden("DEVICE_SWITCH_SOURCE_REQUIRED");
    let envelope: Record<string, unknown>;
    try {
      const parsed: unknown = JSON.parse(request.envelope);
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) throw new Error();
      envelope = parsed as Record<string, unknown>;
      const keys = Object.keys(envelope).sort().join(",");
      if (keys !== "ciphertext,nonce,requestId,salt,signature,targetDeviceId" ||
          typeof envelope.requestId !== "string" || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(envelope.requestId) ||
          typeof envelope.targetDeviceId !== "string" || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(envelope.targetDeviceId) ||
          typeof envelope.salt !== "string" || !/^[A-Za-z0-9_-]{43}$/.test(envelope.salt) ||
          typeof envelope.nonce !== "string" || !/^[A-Za-z0-9_-]{16}$/.test(envelope.nonce) ||
          typeof envelope.ciphertext !== "string" || !/^[A-Za-z0-9_-]{64}$/.test(envelope.ciphertext) ||
          typeof envelope.signature !== "string" || !/^[A-Za-z0-9_-]{80,128}$/.test(envelope.signature)) throw new Error();
    } catch {
      throw badRequest("DEVICE_SWITCH_QR_ENVELOPE_INVALID", "Dữ liệu chuyển khóa không hợp lệ.");
    }
    const result = await this.db.query(
      "UPDATE device_switch_qr_challenges q SET encrypted_key_envelope=coalesce(q.encrypted_key_envelope,$1) " +
      "FROM device_switch_requests r WHERE q.id=$2 AND q.user_id=$3 AND q.source_device_id=$4 " +
      "AND q.source_session_id=$5 AND q.target_request_id=r.id AND r.id=$6 AND r.target_device_id=$7 " +
      "AND r.user_id=q.user_id " +
      "AND r.source_device_id=q.source_device_id AND r.expires_at>now() " +
      "AND r.status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY') " +
      "AND q.verified_at IS NOT NULL AND q.cancelled_at IS NULL AND q.expires_at>now()",
      [request.envelope, request.challengeId, actor.userId, actor.deviceId, actor.sessionId,
        envelope.requestId, envelope.targetDeviceId],
    );
    if (!result.rowCount) throw conflict("DEVICE_SWITCH_QR_EXPIRED", "Không thể chuyển khóa. Hãy bắt đầu lại.");
  }

  async receiveDeviceSwitchQrEnvelope(actor: AuthenticatedActor): Promise<Record<string, unknown>> {
    const requestId = this.requireDeviceSwitchActor(actor);
    const result = await this.db.query<Row>(
      "SELECT q.encrypted_key_envelope FROM device_switch_qr_challenges q " +
      "JOIN device_switch_requests r ON r.id=q.target_request_id AND r.user_id=q.user_id " +
      "JOIN auth_sessions s ON s.id=q.source_session_id AND s.revoked_at IS NULL AND s.refresh_expires_at>now() " +
      "JOIN devices d ON d.id=q.source_device_id AND d.user_id=q.user_id AND d.device_status='ACTIVE' " +
      "WHERE r.id=$1 AND r.user_id=$2 AND r.target_device_id=$3 AND r.expires_at>now() " +
      "AND r.status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY') " +
      "AND q.cancelled_at IS NULL AND q.expires_at>now()",
      [requestId, actor.userId, actor.deviceId],
    );
    if (!result.rowCount) throw conflict("DEVICE_SWITCH_QR_EXPIRED", "Mã QR đã hết hạn. Hãy quét mã mới.");
    return { envelope: result.rows[0].encrypted_key_envelope };
  }

  async cancelDeviceSwitchQr(actor: AuthenticatedActor, challengeId: string): Promise<void> {
    if (actor.switchRequestId) throw forbidden("DEVICE_SWITCH_SOURCE_REQUIRED");
    await this.db.tx(async (client) => {
      const cancelled = await client.query<Row>(
        "UPDATE device_switch_qr_challenges SET cancelled_at=now(), encrypted_key_envelope=NULL " +
        "WHERE id=$1 AND user_id=$2 AND source_device_id=$3 AND source_session_id=$4 AND cancelled_at IS NULL " +
        "RETURNING target_request_id,email_code_id",
        [challengeId, actor.userId, actor.deviceId, actor.sessionId],
      );
      if (!cancelled.rowCount) return;
      const row = cancelled.rows[0];
      if (row.target_request_id) {
        await client.query(
          "UPDATE device_switch_requests SET status='REJECTED' WHERE id=$1 " +
          "AND status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY')", [row.target_request_id],
        );
      }
      if (row.email_code_id) {
        await client.query("UPDATE email_verification_codes SET consumed_at=coalesce(consumed_at,now()) WHERE id=$1", [row.email_code_id]);
      }
    });
  }

  async confirmDeviceSwitchAccountKey(
    actor: AuthenticatedActor,
    request: DeviceSwitchAccountKeyProofDto,
  ): Promise<void> {
    const requestId = this.requireDeviceSwitchActor(actor);
    const result = await this.db.query<Row>(
      "SELECT r.status, r.expires_at, r.source_password_verified_at, u.account_ecdh_public_key " +
      "FROM device_switch_requests r JOIN user_accounts u ON u.id = r.user_id " +
      "JOIN device_switch_qr_challenges q ON q.target_request_id=r.id AND q.user_id=r.user_id " +
      "AND q.source_device_id=r.source_device_id AND q.verified_at IS NOT NULL " +
      "AND q.cancelled_at IS NULL AND q.expires_at>now() " +
      "JOIN auth_sessions s ON s.id=q.source_session_id AND s.revoked_at IS NULL AND s.refresh_expires_at>now() " +
      "WHERE r.id = $1 AND r.user_id = $2 AND r.target_device_id = $3 " +
      "AND r.status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY')",
      [requestId, actor.userId, actor.deviceId],
    );
    const row = result.rows[0];
    if (!row || new Date(String(row.expires_at)).getTime() <= Date.now() ||
        row.source_password_verified_at == null || row.account_ecdh_public_key == null) {
      throw conflict("DEVICE_SWITCH_ACCOUNT_KEY_NOT_READY", "Chưa thể xác nhận khóa tài khoản.");
    }
    const signature = decodeBase64Url(request.signature, 256, "signature");
    let publicKey;
    try {
      publicKey = createPublicKey({
        key: row.account_ecdh_public_key as Buffer,
        format: "der",
        type: "spki",
      });
    } catch {
      throw conflict("ACCOUNT_ECDH_PUBLIC_KEY_INVALID", "The account ECDH public key is invalid.");
    }
    const payload = deviceSwitchAccountKeyProofPayload(requestId, actor.userId, actor.deviceId);
    if (!verifySignature("sha256", payload, publicKey, signature)) {
      throw forbidden("DEVICE_SWITCH_ACCOUNT_KEY_PROOF_INVALID");
    }
    const updated = await this.db.query(
      "UPDATE device_switch_requests r SET account_key_confirmed_at = coalesce(r.account_key_confirmed_at, now()) " +
      "WHERE r.id = $1 AND r.user_id = $2 AND r.target_device_id = $3 " +
      "AND r.status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY') AND r.expires_at > now() " +
      "AND EXISTS (SELECT 1 FROM device_switch_qr_challenges q " +
      "JOIN auth_sessions s ON s.id=q.source_session_id AND s.revoked_at IS NULL AND s.refresh_expires_at>now() " +
      "WHERE q.target_request_id=r.id AND q.verified_at IS NOT NULL AND q.cancelled_at IS NULL AND q.expires_at>now())",
      [requestId, actor.userId, actor.deviceId],
    );
    if (!updated.rowCount) throw conflict("DEVICE_SWITCH_ACCOUNT_KEY_NOT_READY", "Yêu cầu chuyển đổi đã hết hạn.");
  }

  async deviceSwitchManifest(actor: AuthenticatedActor): Promise<Record<string, unknown>> {
    const requestId = this.requireDeviceSwitchActor(actor);
    const request = await this.db.query<Row>(
      "SELECT id FROM device_switch_requests WHERE id = $1 AND user_id = $2 AND target_device_id = $3 " +
      "AND status = 'KEYS_READY' AND expires_at > now()",
      [requestId, actor.userId, actor.deviceId],
    );
    if (!request.rowCount) throw conflict("DEVICE_SWITCH_NOT_READY", "Thiết bị hiện tại chưa hoàn tất chuyển khóa.");

    const [keys, legacyMessages, legacyAttachments, conversations] = await Promise.all([
      this.db.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM conversation_key_epochs e " +
        "JOIN conversation_members cm ON cm.conversation_id = e.conversation_id AND cm.user_id = $1 " +
        "WHERE cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= e.membership_version " +
        "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > e.membership_version)",
        [actor.userId],
      ),
      this.db.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM encrypted_messages m " +
        "JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = $1 " +
        "WHERE m.protocol_version = 1 AND cm.member_status = 'ACTIVE' " +
        "AND cm.joined_membership_version <= m.membership_version " +
        "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > m.membership_version)",
        [actor.userId],
      ),
      this.db.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM attachments a " +
        "JOIN conversation_members cm ON cm.conversation_id = a.conversation_id AND cm.user_id = $1 " +
        "WHERE a.protocol_version = 1 AND a.attachment_status = 'READY' AND cm.member_status = 'ACTIVE' " +
        "AND cm.joined_membership_version <= a.membership_version " +
        "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > a.membership_version)",
        [actor.userId],
      ),
      this.db.query<Row & { message_count: string; last_sequence: string }>(
        "SELECT cm.conversation_id, count(m.id)::text AS message_count, " +
        "coalesce(max(m.sequence_number), 0)::text AS last_sequence " +
        "FROM conversation_members cm LEFT JOIN encrypted_messages m " +
        "ON m.conversation_id = cm.conversation_id AND m.membership_version >= cm.joined_membership_version " +
        "WHERE cm.user_id = $1 AND cm.member_status = 'ACTIVE' GROUP BY cm.conversation_id " +
        "ORDER BY cm.conversation_id",
        [actor.userId],
      ),
    ]);
    const history = conversations.rows.map((row) => ({
      conversationId: String(row.conversation_id),
      messageCount: Number(row.message_count),
      lastSequence: Number(row.last_sequence),
    }));
    return {
      totalConversationKeys: Number(keys.rows[0]?.count || 0),
      totalLegacyMessageKeys: Number(legacyMessages.rows[0]?.count || 0),
      totalLegacyAttachmentKeys: Number(legacyAttachments.rows[0]?.count || 0),
      totalMessages: history.reduce((total, item) => total + item.messageCount, 0),
      conversations: history,
    };
  }

  async cancelDeviceSwitch(actor: AuthenticatedActor): Promise<void> {
    const requestId = this.requireDeviceSwitchActor(actor);
    const result = await this.db.query(
      "UPDATE device_switch_requests SET status = 'CANCELLED', transfer_token_hash = NULL, " +
      "transfer_token_expires_at = NULL WHERE id = $1 AND user_id = $2 AND target_device_id = $3 " +
      "AND status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY') RETURNING id",
      [requestId, actor.userId, actor.deviceId],
    );
    if (!result.rowCount) throw notFound("DEVICE_SWITCH_REQUEST_NOT_FOUND");
  }

  async completeDeviceSwitch(
    actor: AuthenticatedActor,
    request: DeviceSwitchCompleteDto,
  ): Promise<Record<string, unknown>> {
    const requestId = this.requireDeviceSwitchActor(actor);
    const now = new Date();
    const tokens = {
      accessToken: newOpaqueToken(),
      refreshToken: newOpaqueToken(),
      accessExpiresAt: new Date(now.getTime() + ACCESS_TOKEN_TTL_MS),
      refreshExpiresAt: new Date(now.getTime() + REFRESH_TOKEN_TTL_MS),
    };
    let resultSession: Record<string, unknown> | undefined;
    await this.db.tx(async (client) => {
      await client.query("SELECT id FROM user_accounts WHERE id = $1 FOR UPDATE", [actor.userId]);
      const authorization = await client.query<Row>(
        "SELECT q.id, q.source_device_id FROM device_switch_qr_challenges q " +
        "JOIN auth_sessions s ON s.id=q.source_session_id AND s.user_id=q.user_id " +
        "AND s.device_id=q.source_device_id AND s.revoked_at IS NULL AND s.refresh_expires_at>now() " +
        "WHERE q.target_request_id=$1 AND q.user_id=$2 AND q.verified_at IS NOT NULL " +
        "AND q.cancelled_at IS NULL FOR UPDATE OF q FOR SHARE OF s",
        [requestId, actor.userId],
      );
      if (!authorization.rowCount) throw conflict("DEVICE_SWITCH_OTP_REQUIRED", "Hãy xác thực OTP để chuyển thiết bị.");
      const sourceDeviceId = String(authorization.rows[0].source_device_id);
      // Use the same device-then-request lock order as the key-transfer endpoints.
      const target = await client.query(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'PENDING_SYNC' FOR UPDATE",
        [actor.deviceId, actor.userId],
      );
      const source = await client.query(
        "SELECT id FROM devices WHERE id = $1 AND user_id = $2 AND device_status = 'ACTIVE' FOR UPDATE",
        [sourceDeviceId, actor.userId],
      );
      if (!source.rowCount || !target.rowCount) throw conflict("DEVICE_SWITCH_DEVICE_STATE_CHANGED", "Thiết bị nguồn đã thay đổi.");
      const selected = await client.query<Row>(
        "SELECT * FROM device_switch_requests WHERE id = $1 AND user_id = $2 AND target_device_id = $3 FOR UPDATE",
        [requestId, actor.userId, actor.deviceId],
      );
      const transfer = selected.rows[0];
      if (!transfer || String(transfer.source_device_id) !== sourceDeviceId || transfer.status !== "KEYS_READY" ||
          new Date(String(transfer.expires_at)).getTime() <= now.getTime()) {
        throw conflict("DEVICE_SWITCH_NOT_READY", "Thiết bị hiện tại chưa hoàn tất chuyển khóa.");
      }
      if (transfer.source_password_verified_at == null ||
          now.getTime() - new Date(String(transfer.source_password_verified_at)).getTime() > 60 * 60_000) {
        throw conflict("DEVICE_SWITCH_PASSWORD_REAUTH_REQUIRED", "Thiết bị hiện tại cần xác thực lại OTP.");
      }
      if (transfer.account_key_confirmed_at == null) {
        throw conflict("DEVICE_SWITCH_ACCOUNT_KEY_NOT_CONFIRMED", "Thiết bị mới chưa xác nhận đã nhập khóa tài khoản.");
      }
      await this.requireCompleteTransferredKeys(client, actor.userId, sourceDeviceId, actor.deviceId);

      await client.query(
        "UPDATE devices SET device_status = 'REVOKED', revoked_at = $1 WHERE id = $2 AND user_id = $3",
        [now, sourceDeviceId, actor.userId],
      );
      await client.query(
        "UPDATE auth_sessions SET revoked_at = $1 WHERE user_id = $2 AND device_id = $3 AND revoked_at IS NULL",
        [now, actor.userId, sourceDeviceId],
      );
      await client.query("DELETE FROM device_push_tokens WHERE device_id = $1", [sourceDeviceId]);
      await client.query("DELETE FROM conversation_key_acks WHERE device_id = $1", [sourceDeviceId]);
      await client.query("DELETE FROM conversation_key_envelopes WHERE recipient_device_id = $1", [sourceDeviceId]);
      await client.query("DELETE FROM message_key_envelopes WHERE recipient_device_id = $1", [sourceDeviceId]);
      await client.query("DELETE FROM attachment_key_envelopes WHERE recipient_device_id = $1", [sourceDeviceId]);
      await client.query(
        "UPDATE devices SET device_status = 'ACTIVE', last_seen_at = $1, revoked_at = NULL " +
        "WHERE id = $2 AND user_id = $3 AND device_status = 'PENDING_SYNC'",
        [now, actor.deviceId, actor.userId],
      );
      await client.query(
        "UPDATE device_switch_requests SET status = 'COMPLETED', completed_at = $1, " +
        "transfer_token_hash = NULL, transfer_token_expires_at = NULL WHERE id = $2",
        [now, requestId],
      );
      await client.query(
        "INSERT INTO auth_sessions (id, user_id, device_id, access_token_hash, refresh_token_hash, " +
        "access_expires_at, refresh_expires_at, created_at) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)",
        [randomUUID(), actor.userId, actor.deviceId, hashToken(tokens.accessToken), hashToken(tokens.refreshToken),
          tokens.accessExpiresAt, tokens.refreshExpiresAt, now],
      );
      resultSession = {
        userId: actor.userId,
        deviceId: actor.deviceId,
        accessToken: tokens.accessToken,
        accessTokenExpiresAt: tokens.accessExpiresAt.toISOString(),
        refreshToken: tokens.refreshToken,
        refreshTokenExpiresAt: tokens.refreshExpiresAt.toISOString(),
      };
    });
    this.logAuthEvent("log", "DEVICE_SWITCH_COMPLETED", randomUUID(), {
      accountRef: this.logReference(actor.userId),
      targetDeviceRef: this.logReference(actor.deviceId),
    });
    return resultSession!;
  }

  async logout(actor: AuthenticatedActor): Promise<void> {
    await this.db.tx(async (client) => {
      await client.query(
        "UPDATE auth_sessions SET revoked_at = now() WHERE id = $1 AND revoked_at IS NULL",
        [actor.sessionId],
      );
      await client.query(
        "DELETE FROM device_push_tokens WHERE user_id = $1 AND device_id = $2",
        [actor.userId, actor.deviceId],
      );
    });
  }

  async totpStatus(actor: AuthenticatedActor): Promise<Record<string, unknown>> {
    const result = await this.db.query<{ enabled: boolean }>(
      "SELECT EXISTS (SELECT 1 FROM user_totp_credentials WHERE user_id = $1 AND status = 'ENABLED') AS enabled",
      [actor.userId],
    );
    return { enabled: result.rows[0]?.enabled === true };
  }

  async beginTotpSetup(actor: AuthenticatedActor, request: TotpSetupDto): Promise<Record<string, unknown>> {
    const now = new Date();
    const expiresAt = new Date(now.getTime() + 10 * 60000);
    let setup: { secret: string; provisioningUri: string } | undefined;
    await this.db.tx(async (client) => {
      const accountResult = await client.query<Row>(
        "SELECT email, password_hash FROM user_accounts WHERE id = $1 FOR UPDATE",
        [actor.userId],
      );
      const account = accountResult.rows[0];
      if (!account || !(await this.passwordMatches(request.currentPassword, String(account.password_hash)))) {
        throw badRequest("CURRENT_PASSWORD_INCORRECT", "Mật khẩu hiện tại chưa đúng.");
      }
      const credentialResult = await client.query<Row>(
        "SELECT status FROM user_totp_credentials WHERE user_id = $1 FOR UPDATE",
        [actor.userId],
      );
      if (credentialResult.rows[0]?.status === "ENABLED") {
        throw conflict("TOTP_ALREADY_ENABLED", "Xác minh 2 bước đã được bật.");
      }

      // A new enrollment always starts from a clean pending state. This also
      // invalidates any setup secret left behind when the app was interrupted.
      await client.query(
        "DELETE FROM user_totp_credentials WHERE user_id = $1 AND status = 'PENDING'",
        [actor.userId],
      );

      const secret = createTotpSecret();
      const encrypted = encryptTotpSecret(actor.userId, secret);
      await client.query(
        "INSERT INTO user_totp_credentials (user_id, status, secret_nonce, encrypted_secret, setup_expires_at, " +
        "failed_attempts, last_failed_at, created_at) " +
        "VALUES ($1, 'PENDING', $2, $3, $4, 0, NULL, $5)",
        [actor.userId, encrypted.nonce, encrypted.ciphertext, expiresAt, now],
      );
      setup = {
        secret,
        provisioningUri: createTotpProvisioningUri(secret, String(account.email)),
      };
    });
    return { ...setup!, expiresAt: expiresAt.toISOString() };
  }

  async confirmTotpSetup(actor: AuthenticatedActor, request: TotpCodeDto): Promise<Record<string, unknown>> {
    const now = new Date();
    let enabled = false;
    await this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT * FROM user_totp_credentials WHERE user_id = $1 FOR UPDATE",
        [actor.userId],
      );
      const credential = selected.rows[0];
      if (!credential || credential.status !== "PENDING") return;
      if (new Date(String(credential.setup_expires_at)).getTime() <= now.getTime()) {
        await client.query("DELETE FROM user_totp_credentials WHERE user_id = $1 AND status = 'PENDING'", [actor.userId]);
        return;
      }
      const secret = decryptTotpSecret(
        actor.userId,
        credential.secret_nonce as Buffer,
        credential.encrypted_secret as Buffer,
      );
      const acceptedStep = verifyTotpCode(secret, request.code, now);
      if (acceptedStep === undefined) {
        const attempts = Number(credential.failed_attempts) + 1;
        if (attempts >= this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5)) {
          await client.query("DELETE FROM user_totp_credentials WHERE user_id = $1 AND status = 'PENDING'", [actor.userId]);
        } else {
          await client.query("UPDATE user_totp_credentials SET failed_attempts = $1 WHERE user_id = $2", [attempts, actor.userId]);
        }
        return;
      }
      await client.query(
        "UPDATE user_totp_credentials SET status = 'ENABLED', setup_expires_at = NULL, enabled_at = $1, " +
        "last_accepted_time_step = $2, failed_attempts = 0, last_failed_at = NULL WHERE user_id = $3",
        [now, acceptedStep, actor.userId],
      );
      enabled = true;
    });
    if (!enabled) throw badRequest("TOTP_CODE_INVALID", "Mã không đúng hoặc đã hết hạn. Hãy thử mã mới nhất.");
    return { enabled: true };
  }

  async cancelTotpSetup(actor: AuthenticatedActor): Promise<void> {
    await this.db.query(
      "DELETE FROM user_totp_credentials WHERE user_id = $1 AND status = 'PENDING'",
      [actor.userId],
    );
  }

  async disableTotp(actor: AuthenticatedActor, request: TotpDisableDto): Promise<void> {
    if (typeof request.code !== "string" || !/^[0-9]{6}$/.test(request.code)) {
      throw badRequest("TOTP_CODE_INVALID", "Nhập một mã xác minh để tiếp tục.");
    }
    const now = new Date();
    let disabled = false;
    await this.db.tx(async (client) => {
      const accountResult = await client.query<Row>(
        "SELECT password_hash FROM user_accounts WHERE id = $1 FOR UPDATE",
        [actor.userId],
      );
      const account = accountResult.rows[0];
      if (!account || !(await this.passwordMatches(request.currentPassword, String(account.password_hash)))) {
        throw badRequest("CURRENT_PASSWORD_INCORRECT", "Mật khẩu hiện tại chưa đúng.");
      }
      const credentialResult = await client.query<Row>(
        "SELECT * FROM user_totp_credentials WHERE user_id = $1 AND status = 'ENABLED' FOR UPDATE",
        [actor.userId],
      );
      const credential = credentialResult.rows[0];
      if (!credential) throw conflict("TOTP_NOT_ENABLED", "Xác minh 2 bước chưa được bật.");
      const maxAttempts = this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5);
      let failedAttempts = Number(credential.failed_attempts);
      const lastFailedAt = credential.last_failed_at == null ? undefined : new Date(String(credential.last_failed_at));
      if (failedAttempts >= maxAttempts && lastFailedAt && now.getTime() - lastFailedAt.getTime() < 15 * 60 * 1000) {
        throw tooManyRequests("TOTP_VERIFICATION_RATE_LIMITED", "Bạn đã nhập sai quá nhiều lần. Hãy thử lại sau 15 phút.");
      }
      if (failedAttempts >= maxAttempts) failedAttempts = 0;
      const secret = decryptTotpSecret(
        actor.userId,
        credential.secret_nonce as Buffer,
        credential.encrypted_secret as Buffer,
      );
      const step = verifyTotpCode(
        secret,
        request.code,
        now,
        credential.last_accepted_time_step == null ? -1 : Number(credential.last_accepted_time_step),
      );
      if (step === undefined) {
        failedAttempts++;
        await client.query(
          "UPDATE user_totp_credentials SET failed_attempts = $1, last_failed_at = $2 WHERE user_id = $3",
          [failedAttempts, now, actor.userId],
        );
        return;
      }
      await client.query(
        "UPDATE user_totp_credentials SET last_accepted_time_step = $1, failed_attempts = 0, " +
        "last_failed_at = NULL WHERE user_id = $2",
        [step, actor.userId],
      );
      await client.query("DELETE FROM user_totp_credentials WHERE user_id = $1", [actor.userId]);
      await client.query("DELETE FROM login_totp_challenges WHERE user_id = $1", [actor.userId]);
      await client.query(
        "UPDATE auth_sessions SET revoked_at = $1 WHERE user_id = $2 AND id <> $3 AND revoked_at IS NULL",
        [now, actor.userId, actor.sessionId],
      );
      disabled = true;
    });
    if (!disabled) throw badRequest("TOTP_CODE_INVALID", "Mã không đúng hoặc đã hết hạn. Hãy thử mã mới nhất.");
  }

  async startPasswordChange(actor: AuthenticatedActor): Promise<Record<string, unknown>> {
    const challengeId = randomUUID();
    const started = await this.db.tx(async (client) => {
      const now = await this.lockPasswordChangeActor(client, actor);
      const expiresAt = new Date(now.getTime() + 10 * 60_000);
      const recent = await client.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM password_change_challenges WHERE user_id=$1 AND created_at>$2",
        [actor.userId, new Date(now.getTime() - 60 * 60_000)],
      );
      if (Number(recent.rows[0].count) >= 10) {
        throw tooManyRequests("PASSWORD_CHANGE_RATE_LIMITED", "Bạn đã thử quá nhiều lần. Hãy thử lại sau.");
      }
      const enabled = await client.query(
        "SELECT 1 FROM user_totp_credentials WHERE user_id=$1 AND status='ENABLED'", [actor.userId],
      );
      const selectedMethod = enabled.rowCount ? "TOTP" : "EMAIL";
      if (selectedMethod === "EMAIL") {
        const emails = await client.query<{ count: string }>(
          "SELECT count(*)::text AS count FROM password_change_challenges " +
          "WHERE user_id=$1 AND method='EMAIL' AND created_at>$2",
          [actor.userId, new Date(now.getTime() - 60 * 60_000)],
        );
        if (Number(emails.rows[0].count) >= 5) {
          throw tooManyRequests("PASSWORD_CHANGE_RATE_LIMITED", "Bạn đã yêu cầu quá nhiều mã. Hãy thử lại sau.");
        }
      }
      const previous = await client.query<{ email_code_id: string | null }>(
        "UPDATE password_change_challenges SET cancelled_at=$1 " +
        "WHERE user_id=$2 AND consumed_at IS NULL AND cancelled_at IS NULL RETURNING email_code_id",
        [now, actor.userId],
      );
      const previousCodes = previous.rows.flatMap((row) => row.email_code_id ? [row.email_code_id] : []);
      if (previousCodes.length) await client.query(
        "UPDATE email_verification_codes SET consumed_at=coalesce(consumed_at,$1) WHERE id=ANY($2::uuid[])",
        [now, previousCodes],
      );
      await this.cancelPending(client, actor.userId, "PASSWORD_CHANGE", now);
      let codeId: string | null = null;
      if (selectedMethod === "EMAIL") {
        codeId = randomUUID();
        const code = makeOtp();
        await client.query(
          "INSERT INTO email_verification_codes (id,user_id,code_hash,expires_at,created_at) VALUES ($1,$2,$3,$4,$5)",
          [codeId, actor.userId, otpHash(code), expiresAt, now],
        );
        await this.enqueueEmail(client, actor.userId, "PASSWORD_CHANGE", codeId, code, now);
      }
      await client.query(
        "INSERT INTO password_change_challenges " +
        "(id,user_id,device_id,session_id,method,email_code_id,created_at,expires_at) VALUES ($1,$2,$3,$4,$5,$6,$7,$8)",
        [challengeId, actor.userId, actor.deviceId, actor.sessionId, selectedMethod, codeId, now, expiresAt],
      );
      return { method: selectedMethod, expiresAt };
    });
    return { challengeId, method: started.method, expiresAt: started.expiresAt.toISOString() };
  }

  async verifyPasswordChange(actor: AuthenticatedActor, request: PasswordChangeVerifyDto): Promise<void> {
    const outcome = await this.db.tx(async (client) => {
      let now = await this.lockPasswordChangeActor(client, actor);
      const selected = await client.query<Row>(
        "SELECT * FROM password_change_challenges WHERE id=$1 AND user_id=$2 AND device_id=$3 AND session_id=$4 FOR UPDATE",
        [request.challengeId, actor.userId, actor.deviceId, actor.sessionId],
      );
      const challenge = selected.rows[0];
      if (!challenge || challenge.cancelled_at || challenge.consumed_at ||
          new Date(String(challenge.expires_at)).getTime() <= now.getTime() || Number(challenge.failed_attempts) >= 5) {
        return "EXPIRED";
      }
      const totpResult = await client.query<Row>(
        "SELECT * FROM user_totp_credentials WHERE user_id=$1 AND status='ENABLED' FOR UPDATE", [actor.userId],
      );
      const credential = totpResult.rows[0];
      now = new Date();
      if (new Date(String(challenge.expires_at)).getTime() <= now.getTime()) return "EXPIRED";
      if ((challenge.method === "TOTP") !== Boolean(credential)) return "EXPIRED";
      // A retry after the server committed verification does not consume a second TOTP.
      if (challenge.verified_at) return "OK";
      let valid = false;
      if (credential) {
        let attempts = Number(credential.failed_attempts);
        const lastFailed = credential.last_failed_at == null ? 0 : new Date(String(credential.last_failed_at)).getTime();
        if (attempts >= this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5) && now.getTime() - lastFailed < 15 * 60_000) {
          return "LOCKED";
        }
        if (attempts >= this.limit("CHATAPP_MAX_TOTP_ATTEMPTS", 5)) attempts = 0;
        const secret = decryptTotpSecret(actor.userId, credential.secret_nonce as Buffer, credential.encrypted_secret as Buffer);
        const step = verifyTotpCode(secret, request.code, now,
          credential.last_accepted_time_step == null ? -1 : Number(credential.last_accepted_time_step));
        if (step === undefined) {
          await client.query("UPDATE user_totp_credentials SET failed_attempts=$1,last_failed_at=$2 WHERE user_id=$3",
            [attempts + 1, now, actor.userId]);
        } else {
          await client.query("UPDATE user_totp_credentials SET last_accepted_time_step=$1,failed_attempts=0,last_failed_at=NULL WHERE user_id=$2",
            [step, actor.userId]);
          valid = true;
        }
      } else {
        const codes = await client.query<Row>(
          "SELECT * FROM email_verification_codes WHERE id=$1 AND user_id=$2 FOR UPDATE",
          [challenge.email_code_id, actor.userId],
        );
        const code = codes.rows[0];
        now = new Date();
        if (new Date(String(challenge.expires_at)).getTime() <= now.getTime() ||
            !code || code.consumed_at || new Date(String(code.expires_at)).getTime() <= now.getTime() ||
            Number(code.failed_attempts) >= 5) return "EXPIRED";
        valid = constantTimeEqual(otpHash(request.code), code.code_hash as Buffer);
        await client.query(
          "UPDATE email_verification_codes SET failed_attempts=failed_attempts+$1, " +
          "consumed_at=CASE WHEN $2 OR failed_attempts+1 >= 5 THEN $3 ELSE consumed_at END WHERE id=$4",
          [valid ? 0 : 1, valid, now, code.id],
        );
      }
      if (!valid) {
        await client.query("UPDATE password_change_challenges SET failed_attempts=failed_attempts+1 WHERE id=$1", [challenge.id]);
        return "INVALID";
      }
      await client.query("UPDATE password_change_challenges SET verified_at=$1 WHERE id=$2", [now, challenge.id]);
      return "OK";
    });
    if (outcome === "LOCKED") throw tooManyRequests("TOTP_VERIFICATION_RATE_LIMITED", "Hãy thử lại sau 15 phút.");
    if (outcome === "INVALID") throw badRequest("PASSWORD_CHANGE_OTP_INVALID", "Mã xác thực không đúng hoặc đã hết hạn.");
    if (outcome !== "OK") throw conflict("PASSWORD_CHANGE_OTP_EXPIRED", "Mã xác thực đã hết hạn. Hãy bắt đầu lại.");
  }

  async cancelPasswordChange(actor: AuthenticatedActor, request: PasswordChangeChallengeDto): Promise<void> {
    await this.db.tx(async (client) => {
      const now = await this.lockPasswordChangeActor(client, actor);
      const cancelled = await client.query<{ email_code_id: string | null }>(
        "UPDATE password_change_challenges SET cancelled_at=$1 " +
        "WHERE id=$2 AND user_id=$3 AND device_id=$4 AND session_id=$5 AND consumed_at IS NULL AND cancelled_at IS NULL " +
        "RETURNING email_code_id",
        [now, request.challengeId, actor.userId, actor.deviceId, actor.sessionId],
      );
      const codeId = cancelled.rows[0]?.email_code_id;
      if (codeId) {
        await client.query("UPDATE email_verification_codes SET consumed_at=coalesce(consumed_at,$1) WHERE id=$2", [now, codeId]);
        await client.query(
          "UPDATE email_otp_outbox SET status='CANCELLED',encrypted_code=NULL,locked_until=NULL,lease_token=NULL, " +
          "last_error_code='CANCELLED' WHERE email_verification_code_id=$1 AND purpose='PASSWORD_CHANGE' AND status='PENDING'",
          [codeId],
        );
      }
    });
  }

  async changePassword(actor: AuthenticatedActor, request: ChangePasswordDto): Promise<Record<string, unknown>> {
    if (!request.challengeId) {
      throw conflict("PASSWORD_CHANGE_OTP_REQUIRED", "Hãy xác thực OTP trước khi đổi mật khẩu.");
    }
    return this.db.tx(async (client) => {
      let now = await this.lockPasswordChangeActor(client, actor);
      const selected = await client.query<Row>(
        "SELECT * FROM password_change_challenges WHERE id=$1 AND user_id=$2 AND device_id=$3 AND session_id=$4 FOR UPDATE",
        [request.challengeId, actor.userId, actor.deviceId, actor.sessionId],
      );
      const challenge = selected.rows[0];
      if (!challenge || !challenge.verified_at || challenge.consumed_at || challenge.cancelled_at ||
          new Date(String(challenge.expires_at)).getTime() <= now.getTime()) {
        throw conflict("PASSWORD_CHANGE_OTP_EXPIRED", "Mã xác thực đã hết hạn. Hãy bắt đầu lại.");
      }
      const enabled = await client.query(
        "SELECT 1 FROM user_totp_credentials WHERE user_id=$1 AND status='ENABLED' FOR SHARE", [actor.userId],
      );
      if ((challenge.method === "TOTP") !== Boolean(enabled.rowCount)) {
        throw conflict("PASSWORD_CHANGE_OTP_EXPIRED", "Phương thức xác thực đã thay đổi. Hãy bắt đầu lại.");
      }
      const passwordHash = await this.passwordHash(request.newPassword);
      now = new Date();
      if (new Date(String(challenge.expires_at)).getTime() <= now.getTime()) {
        throw conflict("PASSWORD_CHANGE_OTP_EXPIRED", "Mã xác thực đã hết hạn. Hãy bắt đầu lại.");
      }
      await client.query("UPDATE user_accounts SET password_hash=$1,updated_at=$2 WHERE id=$3", [passwordHash, now, actor.userId]);
      await client.query("UPDATE password_change_challenges SET consumed_at=$1 WHERE id=$2", [now, challenge.id]);
      await client.query("UPDATE auth_sessions SET revoked_at=$1 WHERE user_id=$2 AND revoked_at IS NULL", [now, actor.userId]);
      await client.query("DELETE FROM device_push_tokens WHERE user_id=$1 AND device_id<>$2", [actor.userId, actor.deviceId]);
      return this.issueSession(actor.userId, actor.deviceId, now, client);
    });
  }

  private async lockPasswordChangeActor(client: PoolClient, actor: AuthenticatedActor): Promise<Date> {
    if (actor.switchRequestId) throw forbidden("PASSWORD_CHANGE_ACTIVE_SESSION_REQUIRED");
    const account = await client.query(
      "SELECT 1 FROM user_accounts WHERE id=$1 AND account_status='ACTIVE' FOR UPDATE", [actor.userId],
    );
    if (!account.rowCount) throw unauthorized();
    const session = await client.query<{ access_expires_at: Date; refresh_expires_at: Date }>(
      "SELECT s.access_expires_at,s.refresh_expires_at FROM auth_sessions s " +
      "JOIN devices d ON d.id=s.device_id AND d.user_id=s.user_id " +
      "WHERE s.id=$1 AND s.user_id=$2 AND s.device_id=$3 AND s.revoked_at IS NULL " +
      "AND d.device_status='ACTIVE' FOR UPDATE OF s FOR SHARE OF d",
      [actor.sessionId, actor.userId, actor.deviceId],
    );
    const checkedAt = new Date();
    if (!session.rowCount || new Date(session.rows[0].access_expires_at).getTime() <= checkedAt.getTime() ||
        new Date(session.rows[0].refresh_expires_at).getTime() <= checkedAt.getTime()) throw unauthorized();
    return checkedAt;
  }

  async passwordResetEmailExists(request: PasswordResetRequestDto): Promise<boolean> {
    const email = normalizeEmail(request.email);
    const result = await this.db.query<{ account_exists: boolean }>(
      "SELECT EXISTS (SELECT 1 FROM user_accounts WHERE email = $1) AS account_exists",
      [email],
    );
    return result.rows[0]?.account_exists === true;
  }

  async requestPasswordReset(request: PasswordResetRequestDto): Promise<void> {
    const email = normalizeEmail(request.email);
    await this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT id, account_status FROM user_accounts WHERE email = $1 FOR UPDATE",
        [email],
      );
      const user = selected.rows[0];
      if (!user) throw notFound("PASSWORD_RESET_EMAIL_NOT_FOUND");
      if (user.account_status !== "ACTIVE") {
        throw badRequest("PASSWORD_RESET_ACCOUNT_UNAVAILABLE", "Tài khoản này chưa thể đặt lại mật khẩu.");
      }
      const now = new Date();
      if (!isLocalProfile()) {
        const maxRequests = this.limit("CHATAPP_MAX_PASSWORD_RESET_REQUESTS_PER_HOUR", 5);
        const recent = await client.query<{ count: string }>(
          "SELECT count(*)::text AS count FROM password_reset_tokens WHERE user_id = $1 AND created_at > $2",
          [user.id, new Date(now.getTime() - 60 * 60000)],
        );
        if (Number(recent.rows[0].count) >= maxRequests) {
          throw tooManyRequests("PASSWORD_RESET_RATE_LIMITED", "Bạn đã yêu cầu quá nhiều mã. Hãy thử lại sau.");
        }
      }
      const rawCode = makeOtp();
      const resetId = randomUUID();
      const expiresAt = new Date(now.getTime() + this.ttl("CHATAPP_PASSWORD_RESET_TTL_MINUTES", 10) * 60000);
      await client.query(
        "UPDATE password_reset_tokens SET consumed_at = $1 WHERE user_id = $2 AND consumed_at IS NULL",
        [now, user.id],
      );
      await this.cancelPending(client, String(user.id), "PASSWORD_RESET", now);
      await client.query(
        "INSERT INTO password_reset_tokens (id, user_id, token_hash, expires_at, created_at) " +
        "VALUES ($1, $2, $3, $4, clock_timestamp())",
        [resetId, user.id, otpHash(rawCode), expiresAt],
      );
      await this.enqueueEmail(client, String(user.id), "PASSWORD_RESET", resetId, rawCode, now);
    });
  }

  async verifyPasswordResetCode(request: PasswordResetVerifyDto): Promise<boolean> {
    const email = normalizeEmail(request.email);
    const now = new Date();
    return this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT id FROM user_accounts WHERE email = $1 AND account_status = 'ACTIVE' FOR UPDATE",
        [email],
      );
      const user = selected.rows[0];
      if (!user) return false;
      return (await this.verifyAndLockPasswordResetToken(client, String(user.id), request.code, now)) !== null;
    });
  }

  async confirmPasswordReset(request: PasswordResetConfirmDto): Promise<boolean> {
    const email = normalizeEmail(request.email);
    const now = new Date();
    return this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT id FROM user_accounts WHERE email = $1 AND account_status = 'ACTIVE' FOR UPDATE",
        [email],
      );
      const user = selected.rows[0];
      if (!user) return false;
      const token = await this.verifyAndLockPasswordResetToken(client, String(user.id), request.code, now);
      if (!token) return false;
      const passwordHash = await this.passwordHash(request.newPassword);
      await client.query("UPDATE user_accounts SET password_hash = $1, updated_at = $2 WHERE id = $3", [passwordHash, now, user.id]);
      await client.query("UPDATE password_reset_tokens SET consumed_at = $1 WHERE id = $2", [now, token.id]);
      await client.query("UPDATE auth_sessions SET revoked_at = $1 WHERE user_id = $2 AND revoked_at IS NULL", [now, user.id]);
      return true;
    });
  }

  private async verifyAndLockPasswordResetToken(
    client: PoolClient,
    userId: string,
    code: string,
    now: Date,
  ): Promise<Row | null> {
    const selectedCode = await client.query<Row>(
      "SELECT * FROM password_reset_tokens WHERE user_id = $1 " +
      "ORDER BY created_at DESC, id DESC LIMIT 1 FOR UPDATE",
      [userId],
    );
    const token = selectedCode.rows[0];
    // Always inspect the newest issued row, even when it was consumed. Otherwise,
    // an older still-active row could become valid again after the newest code is used.
    if (!token || token.consumed_at != null) return null;
    const maxAttempts = this.limit("CHATAPP_MAX_VERIFICATION_CODE_ATTEMPTS", 5);
    if (new Date(String(token.expires_at)).getTime() <= now.getTime() ||
        Number(token.failed_attempts) >= maxAttempts) {
      await client.query("UPDATE password_reset_tokens SET consumed_at = $1 WHERE id = $2", [now, token.id]);
      return null;
    }
    if (!constantTimeEqual(otpHash(code), token.token_hash as Buffer)) {
      await client.query(
        "UPDATE password_reset_tokens SET failed_attempts = failed_attempts + 1, " +
        "consumed_at = CASE WHEN failed_attempts + 1 >= $1 THEN $2 ELSE consumed_at END WHERE id = $3",
        [maxAttempts, now, token.id],
      );
      return null;
    }
    return token;
  }

  async confirmEmailVerification(request: EmailVerificationConfirmDto): Promise<void> {
    const email = normalizeEmail(request.email);
    const result = await this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT id, account_status FROM user_accounts WHERE email = $1 FOR UPDATE",
        [email],
      );
      const user = selected.rows[0];
      if (!user) return "invalid";
      if (user.account_status === "ACTIVE") return "ok";
      if (user.account_status !== "PENDING_EMAIL_VERIFICATION") return "invalid";
      const codeResult = await client.query<Row>(
        "SELECT * FROM email_verification_codes WHERE user_id = $1 AND consumed_at IS NULL " +
        "ORDER BY created_at DESC LIMIT 1 FOR UPDATE",
        [user.id],
      );
      const code = codeResult.rows[0];
      if (!code) return "invalid";
      const maxAttempts = this.limit("CHATAPP_MAX_VERIFICATION_CODE_ATTEMPTS", 5);
      if (new Date(String(code.expires_at)).getTime() <= Date.now() ||
          Number(code.failed_attempts) >= maxAttempts) {
        await client.query("UPDATE email_verification_codes SET consumed_at = now() WHERE id = $1", [code.id]);
        return "invalid";
      }
      if (!constantTimeEqual(otpHash(request.code), code.code_hash as Buffer)) {
        await client.query(
          "UPDATE email_verification_codes SET failed_attempts = failed_attempts + 1, " +
          "consumed_at = CASE WHEN failed_attempts + 1 >= $1 THEN now() ELSE consumed_at END WHERE id = $2",
          [maxAttempts, code.id],
        );
        return "invalid";
      }
      await client.query("UPDATE user_accounts SET account_status = 'ACTIVE', updated_at = now() WHERE id = $1", [user.id]);
      await client.query("UPDATE email_verification_codes SET consumed_at = now() WHERE id = $1", [code.id]);
      return "ok";
    });
    if (result !== "ok") {
      throw badRequest("EMAIL_VERIFICATION_CODE_INVALID", "Mã xác thực email không đúng hoặc đã hết hạn.");
    }
  }

  async resendEmailVerification(request: EmailVerificationResendDto): Promise<void> {
    const email = normalizeEmail(request.email);
    const now = new Date();
    await this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT id FROM user_accounts WHERE email = $1 AND account_status = 'PENDING_EMAIL_VERIFICATION' FOR UPDATE",
        [email],
      );
      const user = selected.rows[0];
      if (!user) return;
      const maxRequests = this.limit("CHATAPP_MAX_EMAIL_VERIFICATION_REQUESTS_PER_HOUR", 5);
      const recent = await client.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM email_verification_codes WHERE user_id = $1 AND created_at > $2",
        [user.id, new Date(now.getTime() - 60 * 60000)],
      );
      if (Number(recent.rows[0].count) >= maxRequests) return;
      await this.issueEmailCode(client, String(user.id), now);
    });
  }

  async authenticateAccessToken(rawToken: string): Promise<AuthenticatedActor | undefined> {
    if (!rawToken || rawToken.length > 256) return undefined;
    const tokenHash = hashToken(rawToken);
    const result = await this.db.query<Row>(
      "SELECT s.id AS session_id, s.user_id, s.device_id FROM auth_sessions s " +
      "JOIN user_accounts u ON u.id = s.user_id AND u.account_status = 'ACTIVE' " +
      "JOIN devices d ON d.id = s.device_id AND d.user_id = s.user_id AND d.device_status = 'ACTIVE' " +
      "WHERE s.access_token_hash = $1 AND s.revoked_at IS NULL AND s.access_expires_at > now() LIMIT 1",
      [tokenHash],
    );
    const session = result.rows[0];
    if (session) {
      const actor: AuthenticatedActor = {
        sessionId: String(session.session_id),
        userId: String(session.user_id),
        deviceId: String(session.device_id),
      };
      await this.recordDeviceActivity(actor.deviceId);
      return actor;
    }
    const switchResult = await this.db.query<Row>(
      "SELECT id, user_id, target_device_id, status FROM device_switch_requests WHERE transfer_token_hash = $1 " +
      "AND transfer_token_expires_at > now() AND expires_at > now() " +
      "AND status IN ('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY', 'REJECTED') LIMIT 1",
      [tokenHash],
    );
    const transfer = switchResult.rows[0];
    if (transfer) {
      const actor: AuthenticatedActor = {
        sessionId: "device-switch:" + String(transfer.id),
        userId: String(transfer.user_id),
        deviceId: String(transfer.target_device_id),
        switchRequestId: String(transfer.id),
        switchStatus: String(transfer.status),
      };
      await this.recordDeviceActivity(actor.deviceId);
      return actor;
    }
    const switchedOut = await this.db.query(
      "SELECT 1 FROM auth_sessions s JOIN devices d ON d.id = s.device_id AND d.user_id = s.user_id " +
      "WHERE s.access_token_hash = $1 AND d.device_status = 'REVOKED' LIMIT 1",
      [tokenHash],
    );
    if (switchedOut.rowCount) throw unauthorized("DEVICE_SWITCHED");
    if (await this.wasTokenInvalidatedByAccountReset(
      (hash) => this.db.query(
        "SELECT 1 FROM invalidated_auth_tokens WHERE token_hash = $1 LIMIT 1",
        [hash],
      ),
      tokenHash,
    )) {
      throw unauthorized("ACCOUNT_DATA_RESET");
    }
    return undefined;
  }

  private async recordDeviceActivity(deviceId: string): Promise<void> {
    const currentTime = Date.now();
    const lastWrite = this.deviceActivityWriteAt.get(deviceId);
    if (lastWrite !== undefined && currentTime - lastWrite < DEVICE_ACTIVITY_WRITE_INTERVAL_MS) return;
    this.deviceActivityWriteAt.set(deviceId, currentTime);

    if (this.deviceActivityWriteAt.size > 5_000 &&
        currentTime - this.lastDeviceActivityCacheCleanupAt >= DEVICE_ACTIVITY_WRITE_INTERVAL_MS * 5) {
      this.lastDeviceActivityCacheCleanupAt = currentTime;
      for (const [cachedDeviceId, touchedAt] of this.deviceActivityWriteAt) {
        if (currentTime - touchedAt >= DEVICE_ACTIVITY_WRITE_INTERVAL_MS * 10) {
          this.deviceActivityWriteAt.delete(cachedDeviceId);
        }
      }
    }

    try {
      await this.db.query(
        "UPDATE devices SET last_seen_at = now() WHERE id = $1 " +
        "AND device_status IN ('ACTIVE', 'PENDING_SYNC') " +
        "AND last_seen_at < now() - INTERVAL '1 minute'",
        [deviceId],
      );
    } catch {
      this.deviceActivityWriteAt.delete(deviceId);
      this.logAuthEvent("warn", "DEVICE_ACTIVITY_TIMESTAMP_UPDATE_FAILED", randomUUID(), {
        deviceRef: this.logReference(deviceId),
      });
    }
  }

  async issueSession(userId: string, deviceId: string, now = new Date(), client?: SqlClient): Promise<Record<string, unknown>> {
    const accessToken = newOpaqueToken();
    const refreshToken = newOpaqueToken();
    const accessExpiresAt = new Date(now.getTime() + ACCESS_TOKEN_TTL_MS);
    const refreshExpiresAt = new Date(now.getTime() + REFRESH_TOKEN_TTL_MS);
    const statement = "INSERT INTO auth_sessions (id, user_id, device_id, access_token_hash, refresh_token_hash, " +
      "access_expires_at, refresh_expires_at, created_at) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)";
    const values = [randomUUID(), userId, deviceId, hashToken(accessToken), hashToken(refreshToken),
      accessExpiresAt, refreshExpiresAt, now];
    if (client) await client.query(statement, values);
    else await this.db.query(statement, values);
    return {
      userId,
      deviceId,
      accessToken,
      accessTokenExpiresAt: accessExpiresAt.toISOString(),
      refreshToken,
      refreshTokenExpiresAt: refreshExpiresAt.toISOString(),
    };
  }

  private createDevice(ownerUserId: string, request: DeviceRegistrationDto): StoredDevice {
    if (!request.label.trim()) throw badRequest("DEVICE_LABEL_REQUIRED", "A device name is required.");
    const agreementKey = decodeBase64Url(request.agreementPublicKey, 512, "agreementPublicKey");
    const signingKey = decodeBase64Url(request.signingPublicKey, 512, "signingPublicKey");
    const signature = decodeBase64Url(request.publicKeySignature, 512, "publicKeySignature");
    try {
      const agreementPublic = createPublicKey({ key: agreementKey, format: "der", type: "spki" });
      const signingPublic = createPublicKey({ key: signingKey, format: "der", type: "spki" });
      if (agreementPublic.asymmetricKeyType !== "ec" ||
          agreementPublic.asymmetricKeyDetails?.namedCurve !== "prime256v1" ||
          signingPublic.asymmetricKeyType !== "ec" ||
          signingPublic.asymmetricKeyDetails?.namedCurve !== "prime256v1") {
        throw badRequest("DEVICE_KEY_CURVE_INVALID", "Device keys must use the P-256 curve.");
      }
      const payload = Buffer.concat([
        Buffer.from("chatapp-v1|device-bundle|" + request.deviceId + "|" + request.keyVersion + "|", "utf8"),
        int32(agreementKey.length),
        agreementKey,
        int32(signingKey.length),
        signingKey,
      ]);
      if (!verifySignature("sha256", payload, signingPublic, signature)) {
        throw badRequest("DEVICE_KEY_SIGNATURE_INVALID", "The device key bundle signature is invalid.");
      }
    } catch (error) {
      if (error instanceof DomainError) throw error;
      throw badRequest("DEVICE_KEY_BUNDLE_INVALID", "The device public keys are invalid.");
    }
    const fingerprint = encodeFingerprint(agreementKey, signingKey);
    if (!constantTimeEqual(Buffer.from(request.fingerprint), Buffer.from(fingerprint))) {
      throw badRequest("DEVICE_FINGERPRINT_INVALID", "The device fingerprint does not match its public keys.");
    }
    return {
      id: request.deviceId,
      userId: ownerUserId,
      label: request.label.trim(),
      agreementPublicKey: agreementKey,
      signingPublicKey: signingKey,
      publicKeySignature: signature,
      fingerprint,
      keyVersion: request.keyVersion,
    };
  }

  private async insertDevice(client: SqlClient, device: StoredDevice, now: Date,
    status: "ACTIVE" | "PENDING_SYNC" = "ACTIVE", mfaVerifiedAt: Date | null = null): Promise<void> {
    await client.query(
      "INSERT INTO devices (id, user_id, label, agreement_public_key, signing_public_key, public_key_signature, " +
      "fingerprint, key_version, device_status, created_at, last_seen_at, mfa_verified_at) " +
      "VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $10, $11)",
      [device.id, device.userId, device.label, device.agreementPublicKey, device.signingPublicKey,
        device.publicKeySignature, device.fingerprint, device.keyVersion, status, now, mfaVerifiedAt],
    );
  }

  private async createOrRotateDeviceSwitch(
    client: SqlClient,
    userId: string,
    targetDeviceId: string,
    now: Date,
  ): Promise<{ requestId: string; token: string; expiresAt: Date }> {
    const active = await client.query<{ id: string }>(
      "SELECT id FROM devices WHERE user_id = $1 AND device_status = 'ACTIVE' FOR UPDATE",
      [userId],
    );
    if (active.rowCount !== 1 || String(active.rows[0].id) === targetDeviceId) {
      throw conflict("DEVICE_SWITCH_SOURCE_UNAVAILABLE", "Không tìm thấy thiết bị hiện tại để chuyển khóa.");
    }
    const sourceDeviceId = String(active.rows[0].id);
    const open = await client.query<Row>(
      "SELECT * FROM device_switch_requests WHERE user_id = $1 AND status IN " +
      "('WAITING_SOURCE_APPROVAL', 'TRANSFERRING_KEYS', 'KEYS_READY') FOR UPDATE",
      [userId],
    );
    const existing = open.rows[0];
    if (existing && new Date(String(existing.expires_at)).getTime() <= now.getTime()) {
      await client.query(
        "UPDATE device_switch_requests SET status = 'EXPIRED', transfer_token_hash = NULL, " +
        "transfer_token_expires_at = NULL WHERE id = $1",
        [existing.id],
      );
    } else if (existing) {
      if (String(existing.target_device_id) !== targetDeviceId ||
          String(existing.source_device_id) !== sourceDeviceId) {
        throw conflict("DEVICE_SWITCH_ALREADY_PENDING", "Đang có một yêu cầu chuyển đổi thiết bị khác.");
      }
      const token = newOpaqueToken();
      const tokenExpiresAt = new Date(now.getTime() + 24 * 60 * 60 * 1000);
      await client.query(
        "UPDATE device_switch_requests SET transfer_token_hash = $1, transfer_token_expires_at = $2 WHERE id = $3",
        [hashToken(token), tokenExpiresAt, existing.id],
      );
      return { requestId: String(existing.id), token, expiresAt: tokenExpiresAt };
    }
    const requestId = randomUUID();
    const token = newOpaqueToken();
    const expiresAt = new Date(now.getTime() + 24 * 60 * 60 * 1000);
    await client.query(
      "INSERT INTO device_switch_requests (id, user_id, source_device_id, target_device_id, status, " +
      "transfer_token_hash, transfer_token_expires_at, expires_at, created_at) " +
      "VALUES ($1, $2, $3, $4, 'WAITING_SOURCE_APPROVAL', $5, $6, $7, $8)",
      [requestId, userId, sourceDeviceId, targetDeviceId, hashToken(token), expiresAt, expiresAt, now],
    );
    return { requestId, token, expiresAt };
  }

  private requireDeviceSwitchActor(actor: AuthenticatedActor): string {
    if (!actor.switchRequestId) throw forbidden("DEVICE_SWITCH_TOKEN_REQUIRED");
    return actor.switchRequestId;
  }

  private async requireCompleteTransferredKeys(
    client: SqlClient,
    userId: string,
    sourceDeviceId: string,
    targetDeviceId: string,
  ): Promise<void> {
    const epochs = await client.query<{ expected: string; source: string; target: string; acknowledged: string }>(
      "SELECT count(*)::text AS expected, count(source.recipient_device_id)::text AS source, " +
      "count(target.recipient_device_id)::text AS target, count(ack.device_id)::text AS acknowledged " +
      "FROM conversation_key_epochs e " +
      "JOIN conversation_members cm ON cm.conversation_id = e.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN conversation_key_envelopes source ON source.conversation_id = e.conversation_id " +
      "AND source.membership_version = e.membership_version AND source.recipient_device_id = $2 " +
      "LEFT JOIN conversation_key_envelopes target ON target.conversation_id = e.conversation_id " +
      "AND target.membership_version = e.membership_version AND target.recipient_device_id = $3 " +
      "LEFT JOIN conversation_key_acks ack ON ack.conversation_id = e.conversation_id " +
      "AND ack.membership_version = e.membership_version AND ack.device_id = $3 " +
      "WHERE cm.member_status = 'ACTIVE' AND cm.joined_membership_version <= e.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > e.membership_version)",
      [userId, sourceDeviceId, targetDeviceId],
    );
    const messageKeys = await client.query<{ expected: string; source: string; target: string }>(
      "SELECT count(*)::text AS expected, count(source.message_id)::text AS source, " +
      "count(target.message_id)::text AS target FROM encrypted_messages m " +
      "JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN message_key_envelopes source ON source.message_id = m.id AND source.recipient_device_id = $2 " +
      "LEFT JOIN message_key_envelopes target ON target.message_id = m.id AND target.recipient_device_id = $3 " +
      "WHERE m.protocol_version = 1 AND cm.member_status = 'ACTIVE' " +
      "AND cm.joined_membership_version <= m.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > m.membership_version)",
      [userId, sourceDeviceId, targetDeviceId],
    );
    const attachmentKeys = await client.query<{ expected: string; source: string; target: string }>(
      "SELECT count(*)::text AS expected, count(source.attachment_id)::text AS source, " +
      "count(target.attachment_id)::text AS target FROM attachments a " +
      "JOIN conversation_members cm ON cm.conversation_id = a.conversation_id AND cm.user_id = $1 " +
      "LEFT JOIN attachment_key_envelopes source ON source.attachment_id = a.id AND source.recipient_device_id = $2 " +
      "LEFT JOIN attachment_key_envelopes target ON target.attachment_id = a.id AND target.recipient_device_id = $3 " +
      "WHERE a.protocol_version = 1 AND a.attachment_status = 'READY' AND cm.member_status = 'ACTIVE' " +
      "AND cm.joined_membership_version <= a.membership_version " +
      "AND (cm.left_membership_version IS NULL OR cm.left_membership_version > a.membership_version)",
      [userId, sourceDeviceId, targetDeviceId],
    );
    const epoch = epochs.rows[0];
    const messages = messageKeys.rows[0];
    const attachments = attachmentKeys.rows[0];
    if (!epoch || epoch.expected !== epoch.source || epoch.expected !== epoch.target ||
        epoch.expected !== epoch.acknowledged || !messages || messages.expected !== messages.source ||
        messages.expected !== messages.target || !attachments || attachments.expected !== attachments.source ||
        attachments.expected !== attachments.target) {
      throw conflict("DEVICE_SWITCH_KEYS_INCOMPLETE", "Thiết bị mới chưa nhận đủ khóa để mở lịch sử.");
    }
  }

  private async requireCompleteHistory(
    client: SqlClient,
    userId: string,
    submitted: DeviceSwitchCompleteDto["history"],
  ): Promise<void> {
    // Serialize with message sequence allocation so a new message cannot land
    // between the final completeness check and the session cutover.
    await client.query(
      "SELECT c.id FROM conversations c JOIN conversation_members cm ON cm.conversation_id = c.id " +
      "WHERE cm.user_id = $1 AND cm.member_status = 'ACTIVE' ORDER BY c.id FOR UPDATE OF c",
      [userId],
    );
    const expected = await client.query<Row & { message_count: string; last_sequence: string }>(
      "SELECT cm.conversation_id, count(m.id)::text AS message_count, " +
      "coalesce(max(m.sequence_number), 0)::text AS last_sequence " +
      "FROM conversation_members cm LEFT JOIN encrypted_messages m " +
      "ON m.conversation_id = cm.conversation_id AND m.membership_version >= cm.joined_membership_version " +
      "WHERE cm.user_id = $1 AND cm.member_status = 'ACTIVE' " +
      "GROUP BY cm.conversation_id ORDER BY cm.conversation_id",
      [userId],
    );
    const proofByConversation = new Map(submitted.map((proof) => [proof.conversationId.toLowerCase(), proof]));
    if (proofByConversation.size !== submitted.length || proofByConversation.size !== expected.rows.length) {
      throw conflict("DEVICE_SWITCH_HISTORY_INCOMPLETE", "Thiết bị mới chưa tải đủ lịch sử trò chuyện.");
    }
    for (const row of expected.rows) {
      const proof = proofByConversation.get(String(row.conversation_id).toLowerCase());
      if (!proof || !proof.historyComplete || proof.downloadedMessageCount !== Number(row.message_count) ||
          proof.lastSequence !== Number(row.last_sequence)) {
        throw conflict("DEVICE_SWITCH_HISTORY_CHANGED", "Lịch sử đã thay đổi trong lúc chuyển. Hãy tiếp tục đồng bộ.");
      }
    }
  }

  private async createLoginTotpChallenge(
    client: SqlClient,
    userId: string,
    deviceId: string,
    fingerprint: string,
    registration: DeviceRegistrationDto | undefined,
    now: Date,
    attemptId: string,
  ): Promise<{ challengeId: string; token: string; expiresAt: Date }> {
    await client.query(
      "DELETE FROM login_totp_challenges WHERE created_at < $1",
      [new Date(now.getTime() - 24 * 60 * 60 * 1000)],
    );
    const windowStart = new Date(now.getTime() - 60 * 60 * 1000);
    const recent = await client.query<{ count: string }>(
      "SELECT count(*)::text AS count FROM login_totp_challenges WHERE user_id = $1 AND created_at > $2",
      [userId, windowStart],
    );
    if (Number(recent.rows[0]?.count || 0) >= this.limit("CHATAPP_MAX_TOTP_CHALLENGES_PER_HOUR", 10)) {
      this.logAuthEvent("warn", "AUTH_LOGIN_MFA_REJECTED", attemptId, {
        reason: "challenge_rate_limit_reached",
      });
      throw tooManyRequests("TOTP_CHALLENGE_RATE_LIMITED", "Bạn đã thử đăng nhập quá nhiều lần. Hãy thử lại sau.");
    }
    const token = newOpaqueToken();
    const challengeId = randomUUID();
    const expiresAt = new Date(now.getTime() + 5 * 60 * 1000);
    await client.query(
      "INSERT INTO login_totp_challenges (id, token_hash, user_id, device_id, device_fingerprint, " +
      "device_registration, expires_at, created_at) VALUES ($1, $2, $3, $4, $5, $6::jsonb, $7, $8)",
      [challengeId, hashToken(token), userId, deviceId, fingerprint,
        registration ? JSON.stringify(registration) : null, expiresAt, now],
    );
    return { challengeId, token, expiresAt };
  }

  private async consumeDeviceLoginProof(
    client: SqlClient,
    device: Row,
    request: LoginDto,
    now: Date,
    attemptId: string,
  ): Promise<void> {
    const deviceRef = this.logReference(String(device.id));
    if (!request.deviceProofNonce || !request.deviceProofSignature) {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "device_proof",
        reason: "proof_missing",
        deviceRef,
      });
      throw this.invalidCredentials();
    }
    let nonce: Buffer;
    let signature: Buffer;
    try {
      nonce = decodeBase64Url(request.deviceProofNonce, 64, "deviceProofNonce");
      signature = decodeBase64Url(request.deviceProofSignature, 128, "deviceProofSignature");
    } catch {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "device_proof",
        reason: "proof_malformed",
        deviceRef,
      });
      throw this.invalidCredentials();
    }
    if (nonce.length !== 32) {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "device_proof",
        reason: "nonce_length_invalid",
        deviceRef,
      });
      throw this.invalidCredentials();
    }
    let proofValid = false;
    try {
      const publicKey = createPublicKey({
        key: device.signing_public_key as Buffer,
        format: "der",
        type: "spki",
      });
      proofValid = verifySignature("sha256", loginProofPayload(String(device.id), nonce), publicKey, signature);
    } catch {
      proofValid = false;
    }
    if (!proofValid) {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "device_proof",
        reason: "signature_invalid",
        deviceRef,
      });
      throw this.invalidCredentials();
    }
    await client.query("DELETE FROM device_login_proof_nonces WHERE created_at < $1", [
      new Date(now.getTime() - 24 * 60 * 60 * 1000),
    ]);
    const inserted = await client.query(
      "INSERT INTO device_login_proof_nonces (device_id, nonce_hash, created_at) VALUES ($1, $2, $3) " +
      "ON CONFLICT (device_id, nonce_hash) DO NOTHING RETURNING device_id",
      [device.id, createHash("sha256").update(nonce).digest(), now],
    );
    if (!inserted.rowCount) {
      this.logAuthEvent("warn", "AUTH_LOGIN_REJECTED", attemptId, {
        stage: "device_proof",
        reason: "proof_replayed",
        deviceRef,
      });
      throw this.invalidCredentials();
    }
  }

  private async issueEmailCode(client: SqlClient, userId: string, now: Date): Promise<Date> {
    await this.cancelPending(client, userId, "EMAIL_VERIFICATION", now);
    await client.query(
      "UPDATE email_verification_codes SET consumed_at = $1 WHERE user_id = $2 AND consumed_at IS NULL",
      [now, userId],
    );
    const rawCode = makeOtp();
    const codeId = randomUUID();
    const expiresAt = new Date(now.getTime() + this.ttl("CHATAPP_EMAIL_VERIFICATION_TTL_MINUTES", 10) * 60000);
    await client.query(
      "INSERT INTO email_verification_codes (id, user_id, code_hash, expires_at, created_at) VALUES ($1, $2, $3, $4, $5)",
      [codeId, userId, otpHash(rawCode), expiresAt, now],
    );
    await this.enqueueEmail(client, userId, "EMAIL_VERIFICATION", codeId, rawCode, now);
    return expiresAt;
  }

  private async enqueueEmail(
    client: SqlClient,
    userId: string | null,
    purpose: "EMAIL_VERIFICATION" | "PASSWORD_RESET" | "DEVICE_SWITCH" | "PASSWORD_CHANGE",
    codeId: string,
    rawCode: string,
    now: Date,
  ): Promise<void> {
    const keyIdColumn = purpose !== "PASSWORD_RESET" ? codeId : null;
    const resetIdColumn = purpose === "PASSWORD_RESET" ? codeId : null;
    await client.query(
      "INSERT INTO email_otp_outbox (id, user_id, purpose, email_verification_code_id, password_reset_token_id, " +
      "encrypted_code, status, attempt_count, next_attempt_at, created_at) " +
      "VALUES ($1, $2, $3, $4, $5, $6, 'PENDING', 0, $7, $7)",
      [randomUUID(), userId, purpose, keyIdColumn, resetIdColumn, encryptQueuedOtp(rawCode), now],
    );
  }

  private async cancelPending(
    client: SqlClient,
    userId: string,
    purpose: "EMAIL_VERIFICATION" | "PASSWORD_RESET" | "DEVICE_SWITCH" | "PASSWORD_CHANGE",
    now: Date,
  ): Promise<void> {
    await client.query(
      "UPDATE email_otp_outbox SET status = 'CANCELLED', encrypted_code = NULL, next_attempt_at = $1, " +
      "last_error_code = 'SUPERSEDED' WHERE user_id = $2 AND purpose = $3 AND status = 'PENDING'",
      [now, userId, purpose],
    );
  }

  private async findByPhoneForLogin(identifier: string): Promise<{ rows: Row[] }> {
    try {
      return await this.db.query<Row>(
        "SELECT id, password_hash, account_status FROM user_accounts WHERE phone_e164 = $1",
        [normalizePhoneE164(identifier)],
      );
    } catch (error) {
      if (error instanceof DomainError) return { rows: [] };
      throw error;
    }
  }

  private async activeSessionOwner(client: PoolClient, session: Row): Promise<boolean> {
    const result = await client.query(
      "SELECT 1 FROM user_accounts u JOIN devices d ON d.user_id = u.id " +
      "WHERE u.id = $1 AND d.id = $2 AND u.account_status = 'ACTIVE' AND d.device_status = 'ACTIVE'",
      [session.user_id, session.device_id],
    );
    return result.rowCount === 1;
  }

  private async passwordHash(password: string): Promise<string> {
    return argon2.hash(password, {
      type: argon2.argon2id,
      memoryCost: 16384,
      timeCost: 2,
      parallelism: 1,
      hashLength: 32,
      salt: randomBytes(16),
    });
  }

  private async passwordMatches(password: string, hash: string): Promise<boolean> {
    try {
      return await argon2.verify(hash, password);
    } catch {
      return false;
    }
  }

  private logAuthEvent(
    level: "log" | "warn",
    event: string,
    attemptId: string,
    fields: Record<string, string | boolean | number | undefined> = {},
  ): void {
    // Keep auth logs useful for correlation while excluding raw identifiers and credentials.
    const message = JSON.stringify({ event, attemptId, ...fields });
    if (level === "warn") {
      this.logger.warn(message);
    } else {
      this.logger.log(message);
    }
  }

  private logReference(value: string | undefined): string | undefined {
    if (!value) return undefined;
    return createHash("sha256").update(value).digest("hex").slice(0, 12);
  }

  private safeDeviceStatus(value: unknown): string {
    const status = String(value);
    return ["ACTIVE", "PENDING_SYNC", "REVOKED"].includes(status) ? status : "OTHER";
  }

  private invalidCredentials(): DomainError {
    return new DomainError(401, "INVALID_CREDENTIALS", "Invalid login details or device.");
  }

  private deviceIdentityConflict(): DomainError {
    return new DomainError(409, "DEVICE_IDENTITY_CONFLICT", "Danh tính thiết bị cần được tạo lại trước khi đăng nhập.");
  }

  private ttl(name: string, fallback: number): number {
    const value = Number(process.env[name] || fallback);
    return Number.isInteger(value) && value > 0 ? value : fallback;
  }

  private limit(name: string, fallback: number): number {
    const value = Number(process.env[name] || fallback);
    return Number.isInteger(value) && value > 0 ? value : fallback;
  }
}

function encodeFingerprint(agreementKey: Buffer, signingKey: Buffer): string {
  return createHash("sha256").update(Buffer.concat([agreementKey, signingKey])).digest("base64url");
}

function loginProofPayload(deviceId: string, nonce: Buffer): Buffer {
  return Buffer.concat([
    Buffer.from("chatapp-v1|login-proof|" + deviceId + "|", "utf8"),
    nonce,
  ]);
}

@Injectable()
export class LocalDemoSmsInbox {
  private readonly messages: Array<{
    userId: string;
    phoneE164: string;
    rawCode: string;
    expiresAt: Date;
  }> = [];
  private readonly maxMessages = this.positiveInteger(
    process.env.CHATAPP_LOCAL_DEMO_SMS_MAX_MESSAGES,
    50,
  );

  record(userId: string, phoneE164: string, rawCode: string, expiresAt: Date): void {
    this.purge();
    this.messages.push({ userId, phoneE164, rawCode, expiresAt });
    while (this.messages.length > this.maxMessages) this.messages.shift();
  }

  latestFor(
    userId: string,
    phoneE164: string,
  ): { phoneE164: string; code: string; expiresAt: string } | undefined {
    this.purge();
    const item = [...this.messages].reverse().find(
      (message) => message.userId === userId && message.phoneE164 === phoneE164,
    );
    return item
      ? { phoneE164: item.phoneE164, code: item.rawCode, expiresAt: item.expiresAt.toISOString() }
      : undefined;
  }

  private purge(): void {
    const now = Date.now();
    for (let index = this.messages.length - 1; index >= 0; index--) {
      if (this.messages[index].expiresAt.getTime() <= now) this.messages.splice(index, 1);
    }
  }

  private positiveInteger(raw: string | undefined, fallback: number): number {
    const parsed = Number(raw || fallback);
    return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : fallback;
  }
}

@Injectable()
export class AuthGuard implements CanActivate {
  constructor(private readonly auth: AuthService) {}

  async canActivate(context: ExecutionContext): Promise<boolean> {
    const request = context.switchToHttp().getRequest<Request>();
    const authorization = request.header("Authorization");
    if (!authorization || !authorization.startsWith("Bearer ")) throw unauthorized();
    const actor = await this.auth.authenticateAccessToken(authorization.slice(7).trim());
    if (!actor) throw unauthorized();
    if (actor.switchRequestId && !this.allowedDeviceSwitchRequest(request, actor)) {
      throw forbidden("DEVICE_SWITCH_ACCESS_RESTRICTED");
    }
    (request as Request & { actor: AuthenticatedActor }).actor = actor;
    return true;
  }

  private allowedDeviceSwitchRequest(request: Request, actor: AuthenticatedActor): boolean {
    const method = request.method.toUpperCase();
    const path = request.path.replace(/\/$/, "");
    if (actor.switchStatus === "REJECTED") {
      return method === "GET" && path === "/v1/auth/device-switch/status";
    }
    if (method === "GET" && [
      "/v1/auth/device-switch/status",
      "/v1/auth/device-switch/qr/envelope",
      "/v1/auth/device-switch/manifest",
      "/v1/me/key-sync-versions",
      "/v1/conversations",
    ].includes(path)) return true;
    if (method === "POST" && [
      "/v1/auth/device-switch/complete",
      "/v1/auth/device-switch/cancel",
      "/v1/auth/device-switch/qr/claim",
      "/v1/auth/device-switch/account-key-proof",
    ].includes(path)) return true;
    if (method === "GET" && /^\/v1\/conversations\/[0-9a-f-]{36}\/messages$/.test(path)) return true;
    if (method === "GET" && /^\/v1\/conversations\/[0-9a-f-]{36}\/key-epochs\/[1-9][0-9]*\/envelope$/.test(path)) return true;
    if (method === "POST" && /^\/v1\/conversations\/[0-9a-f-]{36}\/key-epochs\/[1-9][0-9]*\/ack$/.test(path)) return true;
    return false;
  }
}
