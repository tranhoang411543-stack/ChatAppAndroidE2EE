"use strict";

// Local PostgreSQL only. All test rows and an unapplied migration are rolled back.
const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");
const ts = require("typescript");
const dotenv = require("dotenv");
const { Pool } = require("pg");
require("reflect-metadata");

require.extensions[".ts"] = (module, filename) => {
  const compiled = ts.transpileModule(fs.readFileSync(filename, "utf8"), { compilerOptions: {
    target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS,
    experimentalDecorators: true, emitDecoratorMetadata: true,
  } });
  module._compile(compiled.outputText, filename);
};
const { AuthService, decryptQueuedOtp } = require("../src/auth.service.ts");
const { EmailOtpOutboxWorker } = require("../src/otp-outbox.ts");
const { RegistrationDeviceDto } = require("../src/auth.dto.ts");
const { validate } = require("class-validator");

function localDatabaseConfig() {
  const env = dotenv.parse(fs.readFileSync(path.join(__dirname, "../.env")));
  const url = new URL((env.CHATAPP_DB_URL || "jdbc:postgresql://localhost:5434/chatapp").replace(/^jdbc:/, ""));
  if (!["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)
      || Number(url.port || 5432) !== 5434 || url.pathname !== "/chatapp"
      || (env.CHATAPP_PROFILE && env.CHATAPP_PROFILE !== "local")) {
    throw Error("This test requires the local chatapp database.");
  }
  url.username ||= env.CHATAPP_DB_USERNAME || env.POSTGRES_USER;
  url.password ||= env.CHATAPP_DB_PASSWORD || env.POSTGRES_PASSWORD;
  return { connectionString: url.toString(), connectionTimeoutMillis: 5000 };
}

function makeDevice() {
  const id = crypto.randomUUID();
  const agreement = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const signing = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const agreementBytes = agreement.publicKey.export({ format: "der", type: "spki" });
  const signingBytes = signing.publicKey.export({ format: "der", type: "spki" });
  const length = bytes => { const value = Buffer.alloc(4); value.writeInt32BE(bytes.length); return value; };
  const payload = Buffer.concat([Buffer.from(`chatapp-v1|device-bundle|${id}|1|`),
    length(agreementBytes), agreementBytes, length(signingBytes), signingBytes]);
  return { deviceId: id, label: "Test Android", keyVersion: 1,
    agreementPublicKey: agreementBytes.toString("base64url"),
    signingPublicKey: signingBytes.toString("base64url"),
    publicKeySignature: crypto.sign("sha256", payload, signing.privateKey).toString("base64url"),
    fingerprint: crypto.createHash("sha256").update(agreementBytes).update(signingBytes).digest("base64url") };
}

test("registration waits for OTP, can restart, and safely registers exactly one device", async () => {
  const pool = new Pool(localDatabaseConfig());
  const client = await pool.connect();
  const suffix = crypto.randomBytes(5).toString("hex");
  const email = `register-${suffix}@example.test`;
  const input = { email, handle: `reg_${suffix}`, displayName: "Test User", password: "Fixture password only!" };
  try {
    await client.query("BEGIN");
    const migration = await client.query("SELECT to_regclass('public.pending_registrations') IS NOT NULL AS present");
    if (!migration.rows[0].present) {
      await client.query(fs.readFileSync(path.join(__dirname, "../src/main/resources/db/migration/V20__pending_registration_without_device.sql"), "utf8"));
    }
    const db = { query: (...args) => client.query(...args), tx: callback => callback(client) };
    const auth = new AuthService(db);
    const first = await auth.startRegistration(input);
    const second = await auth.startRegistration(input);
    assert.notEqual(first.registrationId, second.registrationId);
    assert.equal((await client.query("SELECT count(*)::int AS n FROM user_accounts WHERE email=$1", [email])).rows[0].n, 0);

    const otpFor = async id => {
      const result = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o JOIN email_verification_codes c " +
        "ON c.id=o.email_verification_code_id WHERE c.pending_registration_id=$1 ORDER BY c.created_at DESC LIMIT 1", [id]);
      return decryptQueuedOtp(result.rows[0].encrypted_code);
    };
    const oldOtp = await otpFor(first.registrationId);
    let code = await otpFor(second.registrationId);
    const wrong = code === "000000" ? "000001" : "000000";
    await assert.rejects(auth.confirmRegistration({ registrationId: second.registrationId, code: wrong }),
      error => error.code === "EMAIL_VERIFICATION_CODE_INVALID");
    assert.equal((await client.query("SELECT count(*)::int AS n FROM user_accounts WHERE email=$1", [email])).rows[0].n, 0);

    const worker = new EmailOtpOutboxWorker(db);
    const sent = [];
    worker.mailer.sendMail = async mail => { sent.push(mail); };
    const deliveryRow = await client.query("SELECT o.id, o.encrypted_code, c.id AS otp_id FROM email_otp_outbox o " +
      "JOIN email_verification_codes c ON c.id=o.email_verification_code_id WHERE c.pending_registration_id=$1", [first.registrationId]);
    const leaseToken = crypto.randomUUID();
    await client.query("UPDATE email_otp_outbox SET status='PROCESSING', locked_until=now()+interval '2 minutes', lease_token=$1 WHERE id=$2",
      [leaseToken, deliveryRow.rows[0].id]);
    const delivery = { id: deliveryRow.rows[0].id, userId: null, registrationId: first.registrationId,
      otpId: deliveryRow.rows[0].otp_id, purpose: "EMAIL_VERIFICATION", encryptedCode: deliveryRow.rows[0].encrypted_code,
      attempt: 1, leaseToken };
    await worker.deliver(delivery);
    assert.equal(sent[0].to, email);
    assert.match(sent[0].text, new RegExp(oldOtp));
    worker.mailer.close();

    await auth.resendRegistration({ registrationId: second.registrationId });
    let nextCode = await otpFor(second.registrationId);
    if (nextCode === code) {
      await auth.resendRegistration({ registrationId: second.registrationId });
      nextCode = await otpFor(second.registrationId);
    }
    assert.notEqual(nextCode, code);
    await assert.rejects(auth.confirmRegistration({ registrationId: second.registrationId, code }),
      error => error.code === "EMAIL_VERIFICATION_CODE_INVALID");
    code = nextCode;
    const verified = await auth.confirmRegistration({ registrationId: second.registrationId, code });
    assert.equal((await client.query("SELECT account_status FROM user_accounts WHERE id=$1", [verified.userId])).rows[0].account_status, "ACTIVE");
    assert.equal((await client.query("SELECT count(*)::int AS n FROM devices WHERE user_id=$1", [verified.userId])).rows[0].n, 0);
    assert.equal((await client.query("SELECT password_hash FROM pending_registrations WHERE id=$1", [second.registrationId])).rows[0].password_hash, null);
    assert.equal((await auth.confirmRegistration({ registrationId: second.registrationId, code })).userId, verified.userId);
    await assert.rejects(auth.confirmRegistration({ registrationId: first.registrationId, code: oldOtp }),
      error => error.code === "EMAIL_ALREADY_REGISTERED");
    await assert.rejects(auth.startRegistration(input), error => error.code === "EMAIL_ALREADY_REGISTERED");

    const device = makeDevice();
    const missingDevice = new RegistrationDeviceDto();
    missingDevice.setupToken = verified.setupToken;
    assert.ok((await validate(missingDevice)).some(error => error.property === "device"));
    await assert.rejects(auth.completeRegistrationDevice({ setupToken: verified.setupToken + "x", device }),
      error => error.code === "REGISTRATION_SETUP_EXPIRED");
    const realNow = Date.now;
    try {
      Date.now = () => realNow() + 11 * 60 * 1000;
      await assert.rejects(auth.completeRegistrationDevice({ setupToken: verified.setupToken, device }),
        error => error.code === "REGISTRATION_SETUP_EXPIRED");
    } finally { Date.now = realNow; }
    await assert.rejects(auth.completeRegistrationDevice({ setupToken: verified.setupToken,
      device: { ...device, publicKeySignature: "invalid" } }));
    await auth.completeRegistrationDevice({ setupToken: verified.setupToken, device });
    await auth.completeRegistrationDevice({ setupToken: verified.setupToken, device });
    await assert.rejects(auth.completeRegistrationDevice({ setupToken: verified.setupToken, device: makeDevice() }),
      error => error.code === "REGISTRATION_DEVICE_ALREADY_SET");
    assert.equal((await client.query("SELECT count(*)::int AS n FROM devices WHERE user_id=$1 AND device_status='ACTIVE'", [verified.userId])).rows[0].n, 1);
    assert.equal((await client.query("SELECT count(*)::int AS n FROM auth_sessions WHERE user_id=$1", [verified.userId])).rows[0].n, 0);
    await auth.resendRegistration({ registrationId: second.registrationId });
    const recoveryCode = await otpFor(second.registrationId);
    const recovered = await auth.confirmRegistration({ registrationId: second.registrationId, code: recoveryCode });
    await auth.completeRegistrationDevice({ setupToken: recovered.setupToken, device });
    await client.query("UPDATE user_accounts SET account_status='SUSPENDED' WHERE id=$1", [verified.userId]);
    await assert.rejects(auth.resendRegistration({ registrationId: second.registrationId }),
      error => error.code === "REGISTRATION_NOT_FOUND");
    await assert.rejects(auth.completeRegistrationDevice({ setupToken: recovered.setupToken, device }),
      error => error.code === "REGISTRATION_SETUP_EXPIRED");
    await client.query("UPDATE user_accounts SET account_status='ACTIVE' WHERE id=$1", [verified.userId]);
    await client.query("UPDATE devices SET device_status='REVOKED', revoked_at=now() WHERE id=$1", [device.deviceId]);
    await assert.rejects(auth.completeRegistrationDevice({ setupToken: verified.setupToken, device: makeDevice() }),
      error => error.code === "REGISTRATION_DEVICE_ALREADY_SET");

    const legacyId = crypto.randomUUID();
    const legacyEmail = `legacy-${suffix}@example.test`;
    const legacyDevice = makeDevice();
    await client.query("INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) " +
      "VALUES($1,$2,$3,'Old Pending','unusable','PENDING_EMAIL_VERIFICATION')", [legacyId, legacyEmail, `old_${suffix}`]);
    await client.query("INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature,fingerprint,key_version,device_status) " +
      "VALUES($1,$2,'Old',$3,$4,$5,$6,1,'ACTIVE')", [legacyDevice.deviceId, legacyId,
      Buffer.from(legacyDevice.agreementPublicKey, "base64url"), Buffer.from(legacyDevice.signingPublicKey, "base64url"),
      Buffer.from(legacyDevice.publicKeySignature, "base64url"), legacyDevice.fingerprint]);
    const retriedLegacy = await auth.startRegistration({ ...input, email: legacyEmail, handle: `new_${suffix}` });
    assert.equal((await client.query("SELECT device_status FROM devices WHERE id=$1", [legacyDevice.deviceId])).rows[0].device_status, "ACTIVE");
    const legacyOtp = await otpFor(retriedLegacy.registrationId);
    const legacyVerified = await auth.confirmRegistration({ registrationId: retriedLegacy.registrationId, code: legacyOtp });
    assert.equal(legacyVerified.userId, legacyId);
    assert.equal((await client.query("SELECT device_status FROM devices WHERE id=$1", [legacyDevice.deviceId])).rows[0].device_status, "REVOKED");
    await auth.completeRegistrationDevice({ setupToken: legacyVerified.setupToken, device: makeDevice() });
  } finally {
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});
