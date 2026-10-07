import { CanActivate, ExecutionContext, Injectable } from "@nestjs/common";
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
  unauthorized,
} from "./common";
import { DatabaseService, SqlClient } from "./database";
import {
  ChangePasswordDto,
  DeviceRegistrationDto,
  EmailVerificationConfirmDto,
  EmailVerificationResendDto,
  LoginDto,
  PasswordResetConfirmDto,
  PasswordResetRequestDto,
  RefreshDto,
  RegisterDto,
} from "./auth.dto";

const LOCAL_OTP_PEPPER = "chatapp-local-demo-otp-pepper-not-for-production";
const EMAIL_KEY_CONTEXT = Buffer.from("ChatAppAndroid/email-otp-outbox/aes-256-gcm/v1", "utf8");
const EMAIL_CIPHER_CONTEXT = Buffer.from("ChatAppAndroid/email-otp-outbox/payload/v1", "utf8");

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
  constructor(private readonly db: DatabaseService) {}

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
    const accountResult = identifier.includes("@")
      ? await this.db.query<Row>(
          "SELECT id, password_hash, account_status FROM user_accounts WHERE email = $1",
          [normalizeEmail(identifier)],
        )
      : await this.findByPhoneForLogin(identifier);
    const account = accountResult.rows[0];
    if (!account || !(await this.passwordMatches(request.password, String(account.password_hash)))) {
      throw this.invalidCredentials();
    }
    if (account.account_status === "PENDING_EMAIL_VERIFICATION") {
      throw new DomainError(403, "EMAIL_VERIFICATION_REQUIRED", "Hãy xác thực email bằng OTP trước khi đăng nhập.");
    }
    if (account.account_status !== "ACTIVE") throw this.invalidCredentials();

    const userId = String(account.id);
    const now = new Date();
    let deviceId: string | undefined;
    let approvalRequired = false;
    await this.db.tx(async (client) => {
      const deviceResult = await client.query<Row>("SELECT * FROM devices WHERE id = $1 FOR UPDATE", [request.deviceId]);
      const existing = deviceResult.rows[0];
      if (existing) {
        if (String(existing.user_id) !== userId || !["ACTIVE", "PENDING_SYNC"].includes(String(existing.device_status))) {
          throw this.invalidCredentials();
        }
        if (request.device &&
            (request.device.deviceId !== String(existing.id) ||
             !constantTimeEqual(Buffer.from(request.device.fingerprint), Buffer.from(String(existing.fingerprint))))) {
          throw this.invalidCredentials();
        }
        deviceId = String(existing.id);
        await client.query("UPDATE devices SET last_seen_at = $1 WHERE id = $2", [now, deviceId]);
        approvalRequired = existing.device_status === "PENDING_SYNC";
      } else {
        const registration = request.device;
        if (!registration || registration.deviceId !== request.deviceId) throw this.invalidCredentials();
        const fingerprintUsed = await client.query("SELECT 1 FROM devices WHERE fingerprint = $1", [registration.fingerprint]);
        if (fingerprintUsed.rowCount) throw this.invalidCredentials();
        const device = this.createDevice(userId, registration);
        await this.insertDevice(client, device, now, "PENDING_SYNC");
        deviceId = device.id;
        approvalRequired = true;
      }
    });
    if (approvalRequired) {
      throw new DomainError(403, "DEVICE_SYNC_APPROVAL_REQUIRED",
        "Thiết bị mới đang chờ một thiết bị đã đăng nhập xác nhận và chuyển khóa.");
    }
    return this.issueSession(userId, deviceId!, now);
  }

  async refresh(request: RefreshDto): Promise<Record<string, unknown>> {
    const now = new Date();
    const accessToken = newOpaqueToken();
    const refreshToken = newOpaqueToken();
    const accessExpiresAt = new Date(now.getTime() + 15 * 60000);
    const refreshExpiresAt = new Date(now.getTime() + 30 * 24 * 60 * 60000);
    let identity: { userId: string; deviceId: string } | undefined;
    await this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT * FROM auth_sessions WHERE refresh_token_hash = $1 FOR UPDATE",
        [hashToken(request.refreshToken)],
      );
      const session = selected.rows[0];
      if (!session || session.revoked_at || new Date(String(session.refresh_expires_at)).getTime() <= now.getTime()) {
        throw unauthorized("REFRESH_TOKEN_INVALID");
      }
      if (!(await this.activeSessionOwner(client, session))) throw unauthorized("REFRESH_TOKEN_INVALID");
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

  async logout(actor: AuthenticatedActor): Promise<void> {
    await this.db.query(
      "UPDATE auth_sessions SET revoked_at = now() WHERE id = $1 AND revoked_at IS NULL",
      [actor.sessionId],
    );
  }

  async changePassword(actor: AuthenticatedActor, request: ChangePasswordDto): Promise<Record<string, unknown>> {
    const now = new Date();
    await this.db.tx(async (client) => {
      const selected = await client.query<Row>("SELECT password_hash FROM user_accounts WHERE id = $1 FOR UPDATE", [actor.userId]);
      const user = selected.rows[0];
      if (!user) throw unauthorized();
      if (!(await this.passwordMatches(request.currentPassword, String(user.password_hash)))) {
        throw badRequest("CURRENT_PASSWORD_INCORRECT", "The current password is incorrect.");
      }
      const passwordHash = await this.passwordHash(request.newPassword);
      await client.query("UPDATE user_accounts SET password_hash = $1, updated_at = $2 WHERE id = $3", [passwordHash, now, actor.userId]);
      await client.query("UPDATE auth_sessions SET revoked_at = $1 WHERE user_id = $2 AND revoked_at IS NULL", [now, actor.userId]);
    });
    return this.issueSession(actor.userId, actor.deviceId, now);
  }

  async requestPasswordReset(request: PasswordResetRequestDto): Promise<void> {
    const email = normalizeEmail(request.email);
    const now = new Date();
    const rawCode = makeOtp();
    const resetId = randomUUID();
    const expiresAt = new Date(now.getTime() + this.ttl("CHATAPP_PASSWORD_RESET_TTL_MINUTES", 10) * 60000);
    await this.db.tx(async (client) => {
      const selected = await client.query<Row>(
        "SELECT id FROM user_accounts WHERE email = $1 AND account_status = 'ACTIVE' FOR UPDATE",
        [email],
      );
      const user = selected.rows[0];
      if (!user) return;
      const maxRequests = this.limit("CHATAPP_MAX_PASSWORD_RESET_REQUESTS_PER_HOUR", 5);
      const recent = await client.query<{ count: string }>(
        "SELECT count(*)::text AS count FROM password_reset_tokens WHERE user_id = $1 AND created_at > $2",
        [user.id, new Date(now.getTime() - 60 * 60000)],
      );
      if (Number(recent.rows[0].count) >= maxRequests) return;
      await client.query(
        "UPDATE password_reset_tokens SET consumed_at = $1 WHERE user_id = $2 AND consumed_at IS NULL",
        [now, user.id],
      );
      await this.cancelPending(client, String(user.id), "PASSWORD_RESET", now);
      await client.query(
        "INSERT INTO password_reset_tokens (id, user_id, token_hash, expires_at, created_at) VALUES ($1, $2, $3, $4, $5)",
        [resetId, user.id, otpHash(rawCode), expiresAt, now],
      );
      await this.enqueueEmail(client, String(user.id), "PASSWORD_RESET", resetId, rawCode, now);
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
      const selectedCode = await client.query<Row>(
        "SELECT * FROM password_reset_tokens WHERE user_id = $1 AND consumed_at IS NULL " +
        "ORDER BY created_at DESC LIMIT 1 FOR UPDATE",
        [user.id],
      );
      const token = selectedCode.rows[0];
      if (!token) return false;
      const maxAttempts = this.limit("CHATAPP_MAX_VERIFICATION_CODE_ATTEMPTS", 5);
      if (new Date(String(token.expires_at)).getTime() <= now.getTime() ||
          Number(token.failed_attempts) >= maxAttempts) {
        await client.query("UPDATE password_reset_tokens SET consumed_at = $1 WHERE id = $2", [now, token.id]);
        return false;
      }
      if (!constantTimeEqual(otpHash(request.code), token.token_hash as Buffer)) {
        const next = Number(token.failed_attempts) + 1;
        await client.query(
          "UPDATE password_reset_tokens SET failed_attempts = $1, consumed_at = CASE WHEN $1 >= $2 THEN $3 ELSE consumed_at END WHERE id = $4",
          [next, maxAttempts, now, token.id],
        );
        return false;
      }
      const passwordHash = await this.passwordHash(request.newPassword);
      await client.query("UPDATE user_accounts SET password_hash = $1, updated_at = $2 WHERE id = $3", [passwordHash, now, user.id]);
      await client.query("UPDATE password_reset_tokens SET consumed_at = $1 WHERE id = $2", [now, token.id]);
      await client.query("UPDATE auth_sessions SET revoked_at = $1 WHERE user_id = $2 AND revoked_at IS NULL", [now, user.id]);
      return true;
    });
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
        const next = Number(code.failed_attempts) + 1;
        await client.query(
          "UPDATE email_verification_codes SET failed_attempts = $1, consumed_at = CASE WHEN $1 >= $2 THEN now() ELSE consumed_at END WHERE id = $3",
          [next, maxAttempts, code.id],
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
    const result = await this.db.query<Row>(
      "SELECT s.id AS session_id, s.user_id, s.device_id FROM auth_sessions s " +
      "JOIN user_accounts u ON u.id = s.user_id AND u.account_status = 'ACTIVE' " +
      "JOIN devices d ON d.id = s.device_id AND d.user_id = s.user_id AND d.device_status = 'ACTIVE' " +
      "WHERE s.access_token_hash = $1 AND s.revoked_at IS NULL AND s.access_expires_at > now() LIMIT 1",
      [hashToken(rawToken)],
    );
    const session = result.rows[0];
    return session ? {
      sessionId: String(session.session_id),
      userId: String(session.user_id),
      deviceId: String(session.device_id),
    } : undefined;
  }

  async issueSession(userId: string, deviceId: string, now = new Date()): Promise<Record<string, unknown>> {
    const accessToken = newOpaqueToken();
    const refreshToken = newOpaqueToken();
    const accessExpiresAt = new Date(now.getTime() + 15 * 60000);
    const refreshExpiresAt = new Date(now.getTime() + 30 * 24 * 60 * 60000);
    await this.db.query(
      "INSERT INTO auth_sessions (id, user_id, device_id, access_token_hash, refresh_token_hash, " +
      "access_expires_at, refresh_expires_at, created_at) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)",
      [randomUUID(), userId, deviceId, hashToken(accessToken), hashToken(refreshToken), accessExpiresAt, refreshExpiresAt, now],
    );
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
    status: "ACTIVE" | "PENDING_SYNC" = "ACTIVE"): Promise<void> {
    await client.query(
      "INSERT INTO devices (id, user_id, label, agreement_public_key, signing_public_key, public_key_signature, " +
      "fingerprint, key_version, device_status, created_at, last_seen_at) " +
      "VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $10)",
      [device.id, device.userId, device.label, device.agreementPublicKey, device.signingPublicKey,
        device.publicKeySignature, device.fingerprint, device.keyVersion, status, now],
    );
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
    userId: string,
    purpose: "EMAIL_VERIFICATION" | "PASSWORD_RESET",
    codeId: string,
    rawCode: string,
    now: Date,
  ): Promise<void> {
    const keyIdColumn = purpose === "EMAIL_VERIFICATION" ? codeId : null;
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
    purpose: "EMAIL_VERIFICATION" | "PASSWORD_RESET",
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

  private invalidCredentials(): DomainError {
    return new DomainError(401, "INVALID_CREDENTIALS", "Invalid login details or device.");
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
    (request as Request & { actor: AuthenticatedActor }).actor = actor;
    return true;
  }
}
