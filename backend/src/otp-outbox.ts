import { Injectable, Logger, OnModuleDestroy, OnModuleInit } from "@nestjs/common";
import { PoolClient, QueryResultRow } from "pg";
import * as nodemailer from "nodemailer";
import { DatabaseService, SqlClient } from "./database";
import { decryptQueuedOtp } from "./auth.service";
import { randomUUID } from "node:crypto";

type Purpose = "EMAIL_VERIFICATION" | "PASSWORD_RESET" | "DEVICE_SWITCH" | "PASSWORD_CHANGE";
type Status = "EXPIRED" | "FAILED" | "PENDING";

interface Row extends QueryResultRow {
  [key: string]: unknown;
}

interface Delivery {
  id: string;
  userId: string | null;
  registrationId: string | null;
  otpId: string;
  purpose: Purpose;
  encryptedCode: Buffer;
  attempt: number;
  leaseToken: string;
}

@Injectable()
export class EmailOtpOutboxWorker implements OnModuleInit, OnModuleDestroy {
  private readonly logger = new Logger(EmailOtpOutboxWorker.name);
  private readonly mailer: nodemailer.Transporter;
  private timer: NodeJS.Timeout | undefined;
  private active = false;
  private lastPurge = 0;
  private readonly maxAttempts = this.positiveInteger("CHATAPP_EMAIL_OTP_OUTBOX_MAX_ATTEMPTS", 5);
  private readonly leaseSeconds = Math.max(30, this.positiveInteger("CHATAPP_EMAIL_OTP_OUTBOX_LEASE_SECONDS", 120));
  private readonly backoffSeconds = [5, 20, 60, 180];

  constructor(private readonly db: DatabaseService) {
    const host = process.env.CHATAPP_SMTP_HOST || "smtp.gmail.com";
    const port = this.positiveInteger("CHATAPP_SMTP_PORT", 587);
    const username = process.env.CHATAPP_SMTP_USERNAME || "";
    const password = process.env.CHATAPP_SMTP_PASSWORD || "";
    const authEnabled = (process.env.CHATAPP_SMTP_AUTH || "true").toLowerCase() === "true";
    this.mailer = nodemailer.createTransport({
      host,
      port,
      secure: port === 465,
      ignoreTLS: (process.env.CHATAPP_SMTP_STARTTLS_ENABLE || "true").toLowerCase() !== "true",
      requireTLS: (process.env.CHATAPP_SMTP_STARTTLS_REQUIRED || "true").toLowerCase() === "true",
      ...(authEnabled && username && password ? { auth: { user: username, pass: password } } : {}),
      connectionTimeout: 5000,
      greetingTimeout: 5000,
      socketTimeout: 5000,
    });
  }

  async onModuleInit(): Promise<void> {
    await this.db.ready;
    const interval = Math.max(250, this.positiveInteger("CHATAPP_EMAIL_OTP_OUTBOX_POLL_INTERVAL_MS", 1000));
    this.timer = setInterval(() => { void this.dispatchNext(); }, interval);
    this.timer.unref();
  }

  async onModuleDestroy(): Promise<void> {
    if (this.timer) clearInterval(this.timer);
    this.mailer.close();
  }

  private async dispatchNext(): Promise<void> {
    if (this.active) return;
    this.active = true;
    try {
      const delivery = await this.claimNext(new Date());
      if (delivery) await this.deliver(delivery);
      if (Date.now() - this.lastPurge > 24 * 60 * 60 * 1000) {
        this.lastPurge = Date.now();
        await this.db.query("DELETE FROM device_switch_qr_challenges WHERE expires_at < now() - interval '1 day'");
        await this.db.query("DELETE FROM password_change_challenges WHERE expires_at < now() - interval '1 day'");
        await this.db.query(
          "DELETE FROM email_otp_outbox WHERE created_at < now() - interval '30 days' " +
          "AND status IN ('SENT', 'FAILED', 'CANCELLED', 'EXPIRED')",
        );
        await this.db.query(
          "DELETE FROM pending_registrations WHERE " +
          "(verified_user_id IS NULL AND updated_at < now() - interval '1 day') OR " +
          "(completed_at IS NOT NULL AND completed_at < now() - interval '30 days')",
        );
      }
    } catch {
      this.logger.warn("OTP email outbox processing is temporarily unavailable.");
    } finally {
      this.active = false;
    }
  }

  private async claimNext(now: Date): Promise<Delivery | undefined> {
    return this.db.tx(async (client) => {
      await client.query(
        "UPDATE email_otp_outbox o SET status = 'EXPIRED', encrypted_code = NULL, locked_until = NULL, " +
        "lease_token = NULL, last_error_code = 'OTP_NO_LONGER_VALID' " +
        "WHERE (o.status = 'PENDING' OR (o.status = 'PROCESSING' AND o.locked_until <= $1)) AND (" +
        "(o.purpose IN ('EMAIL_VERIFICATION', 'DEVICE_SWITCH', 'PASSWORD_CHANGE') AND NOT EXISTS (SELECT 1 FROM email_verification_codes c " +
        "WHERE c.id = o.email_verification_code_id AND c.consumed_at IS NULL AND c.expires_at > $1)) OR " +
        "(o.purpose = 'PASSWORD_RESET' AND NOT EXISTS (SELECT 1 FROM password_reset_tokens t " +
        "WHERE t.id = o.password_reset_token_id AND t.consumed_at IS NULL AND t.expires_at > $1)))",
        [now],
      );
      await client.query(
        "UPDATE email_otp_outbox SET status = 'FAILED', encrypted_code = NULL, locked_until = NULL, " +
        "lease_token = NULL, last_error_code = 'ATTEMPTS_EXHAUSTED' WHERE attempt_count >= $1 " +
        "AND (status = 'PENDING' OR (status = 'PROCESSING' AND locked_until <= $2))",
        [this.maxAttempts, now],
      );
      const selected = await client.query<Row>(
        "SELECT o.id, o.user_id, e.pending_registration_id, COALESCE(o.email_verification_code_id, o.password_reset_token_id) AS otp_id, " +
        "o.purpose, o.encrypted_code, o.attempt_count + 1 AS attempt " +
        "FROM email_otp_outbox o LEFT JOIN email_verification_codes e ON e.id = o.email_verification_code_id " +
        "LEFT JOIN password_reset_tokens p ON p.id = o.password_reset_token_id " +
        "WHERE o.attempt_count < $1 AND ((o.status = 'PENDING' AND o.next_attempt_at <= $2) OR " +
        "(o.status = 'PROCESSING' AND o.locked_until <= $2)) AND " +
        "((o.purpose IN ('EMAIL_VERIFICATION', 'DEVICE_SWITCH', 'PASSWORD_CHANGE') AND e.consumed_at IS NULL AND e.expires_at > $2) OR " +
        "(o.purpose = 'PASSWORD_RESET' AND p.consumed_at IS NULL AND p.expires_at > $2)) " +
        "ORDER BY o.next_attempt_at, o.created_at LIMIT 1 FOR UPDATE OF o SKIP LOCKED",
        [this.maxAttempts, now],
      );
      const row = selected.rows[0];
      if (!row) return undefined;
      const leaseToken = randomUUID();
      await client.query(
        "UPDATE email_otp_outbox SET status = 'PROCESSING', attempt_count = attempt_count + 1, " +
        "locked_until = $1, lease_token = $2 WHERE id = $3",
        [new Date(now.getTime() + this.leaseSeconds * 1000), leaseToken, row.id],
      );
      return {
        id: String(row.id),
        userId: row.user_id == null ? null : String(row.user_id),
        registrationId: row.pending_registration_id == null ? null : String(row.pending_registration_id),
        otpId: String(row.otp_id),
        purpose: String(row.purpose) as Purpose,
        encryptedCode: row.encrypted_code as Buffer,
        attempt: Number(row.attempt),
        leaseToken,
      };
    });
  }

  private async deliver(delivery: Delivery): Promise<void> {
    if (!(await this.isOtpActive(delivery.purpose, delivery.otpId, new Date()))) {
      await this.finish(delivery, "EXPIRED", "OTP_NO_LONGER_VALID");
      return;
    }
    const recipientResult = delivery.registrationId
      ? await this.db.query<Row>(
          "SELECT p.email FROM pending_registrations p LEFT JOIN user_accounts u ON u.id = p.verified_user_id " +
          "WHERE p.id = $1 AND (p.verified_user_id IS NULL OR u.account_status = 'ACTIVE')",
          [delivery.registrationId],
        )
      : await this.db.query<Row>(
          "SELECT email FROM user_accounts WHERE id = $1 AND account_status = $2",
          [delivery.userId, delivery.purpose === "EMAIL_VERIFICATION" ? "PENDING_EMAIL_VERIFICATION" : "ACTIVE"],
        );
    const recipient = recipientResult.rows[0];
    if (!recipient) {
      await this.finish(delivery, "EXPIRED", "ACCOUNT_NO_LONGER_ELIGIBLE");
      return;
    }

    let rawCode: string;
    try {
      rawCode = decryptQueuedOtp(delivery.encryptedCode);
    } catch {
      await this.finish(delivery, "FAILED", "OUTBOX_PAYLOAD_UNREADABLE");
      this.logger.warn("An OTP email could not be decrypted; outboxId=" + delivery.id);
      return;
    }
    const sender = process.env.CHATAPP_SMTP_USERNAME || "";
    const verification = delivery.purpose === "EMAIL_VERIFICATION";
    try {
      await this.mailer.sendMail({
        to: String(recipient.email),
        from: '"ChatAppAndroid" <' + sender + ">",
        subject: verification ? "ChatAppAndroid - Mã xác thực email"
          : delivery.purpose === "DEVICE_SWITCH" ? "ChatAppAndroid - Mã chuyển đổi thiết bị"
            : delivery.purpose === "PASSWORD_CHANGE" ? "ChatAppAndroid - Mã đổi mật khẩu"
            : "ChatAppAndroid - Mã đặt lại mật khẩu",
        text: (verification
          ? "Mã xác thực email ChatAppAndroid của bạn là:"
          : delivery.purpose === "DEVICE_SWITCH" ? "Mã xác thực chuyển đổi thiết bị ChatAppAndroid của bạn là:"
            : delivery.purpose === "PASSWORD_CHANGE" ? "Mã xác thực đổi mật khẩu ChatAppAndroid của bạn là:"
            : "Mã đặt lại mật khẩu ChatAppAndroid của bạn là:") +
          "\n\n" + rawCode + "\n\nMã hết hạn sau 10 phút. Không chia sẻ mã này với bất kỳ ai.",
      });
      await this.db.query(
        "UPDATE email_otp_outbox SET status = 'SENT', encrypted_code = NULL, locked_until = NULL, " +
        "lease_token = NULL, sent_at = now(), last_error_code = NULL " +
        "WHERE id = $1 AND status = 'PROCESSING' AND lease_token = $2",
        [delivery.id, delivery.leaseToken],
      );
    } catch {
      await this.retry(delivery, "SMTP_DELIVERY_FAILED");
      this.logger.warn("OTP email delivery failed; outboxId=" + delivery.id + ", attempt=" + delivery.attempt);
    }
  }

  private async retry(delivery: Delivery, errorCode: string): Promise<void> {
    const now = new Date();
    await this.db.tx(async (client) => {
      const active = await this.isOtpActive(delivery.purpose, delivery.otpId, now, client);
      const status: Status = !active ? "EXPIRED" : delivery.attempt >= this.maxAttempts ? "FAILED" : "PENDING";
      const delay = this.backoffSeconds[
        Math.min(Math.max(delivery.attempt - 1, 0), this.backoffSeconds.length - 1)
      ];
      await client.query(
        "UPDATE email_otp_outbox SET status = $1, " +
        "encrypted_code = CASE WHEN $2 THEN NULL ELSE encrypted_code END, next_attempt_at = $3, " +
        "locked_until = NULL, lease_token = NULL, last_error_code = $4 " +
        "WHERE id = $5 AND status = 'PROCESSING' AND lease_token = $6",
        [status, status !== "PENDING", new Date(now.getTime() + delay * 1000), errorCode,
          delivery.id, delivery.leaseToken],
      );
    });
  }

  private async finish(
    delivery: Delivery,
    status: "EXPIRED" | "FAILED",
    errorCode: string,
  ): Promise<void> {
    await this.db.query(
      "UPDATE email_otp_outbox SET status = $1, encrypted_code = NULL, locked_until = NULL, " +
      "lease_token = NULL, last_error_code = $2 " +
      "WHERE id = $3 AND status = 'PROCESSING' AND lease_token = $4",
      [status, errorCode, delivery.id, delivery.leaseToken],
    );
  }

  private async isOtpActive(
    purpose: Purpose,
    otpId: string,
    now: Date,
    client?: SqlClient,
  ): Promise<boolean> {
    const sql = purpose !== "PASSWORD_RESET"
      ? "SELECT EXISTS(SELECT 1 FROM email_verification_codes WHERE id = $1 AND consumed_at IS NULL AND expires_at > $2) AS active"
      : "SELECT EXISTS(SELECT 1 FROM password_reset_tokens WHERE id = $1 AND consumed_at IS NULL AND expires_at > $2) AS active";
    const result = client
      ? await client.query<{ active: boolean }>(sql, [otpId, now])
      : await this.db.query<{ active: boolean }>(sql, [otpId, now]);
    return result.rows[0].active;
  }

  private positiveInteger(name: string, fallback: number): number {
    const parsed = Number(process.env[name] || fallback);
    return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : fallback;
  }
}
