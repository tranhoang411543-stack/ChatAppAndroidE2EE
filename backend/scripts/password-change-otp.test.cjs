"use strict";

// Uses only an isolated schema inside a rolled-back local PostgreSQL transaction.
const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");
const ts = require("typescript");
const dotenv = require("dotenv");
const argon2 = require("argon2");
const { Pool } = require("pg");
const { Module, ValidationPipe } = require("@nestjs/common");
const { NestFactory } = require("@nestjs/core");
require("reflect-metadata");

require.extensions[".ts"] = (module, filename) => {
  const compiled = ts.transpileModule(fs.readFileSync(filename, "utf8"), { compilerOptions: {
    target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS,
    experimentalDecorators: true, emitDecoratorMetadata: true,
  } });
  module._compile(compiled.outputText, filename);
};
const { AuthService, AuthGuard, decryptQueuedOtp } = require("../src/auth.service.ts");
const { AuthController } = require("../src/auth.controller.ts");
const { ApiExceptionFilter, hashToken } = require("../src/common.ts");
const { EmailOtpOutboxWorker } = require("../src/otp-outbox.ts");
const { encryptTotpSecret } = require("../src/totp.ts");

function localDatabaseConfig() {
  const env = dotenv.parse(fs.readFileSync(path.join(__dirname, "../.env")));
  const url = new URL((env.CHATAPP_DB_URL || "jdbc:postgresql://localhost:5434/chatapp").replace(/^jdbc:/, ""));
  if (!["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)
      || Number(url.port || 5432) !== 5434 || url.pathname !== "/chatapp"
      || (env.CHATAPP_PROFILE && env.CHATAPP_PROFILE !== "local")) throw Error("Local database required.");
  url.username ||= env.CHATAPP_DB_USERNAME || env.POSTGRES_USER;
  url.password ||= env.CHATAPP_DB_PASSWORD || env.POSTGRES_PASSWORD;
  return { connectionString: url.toString(), connectionTimeoutMillis: 5000 };
}

function totp(secret) {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  let buffer = 0, bits = 0;
  const bytes = [];
  for (const char of secret) {
    buffer = (buffer << 5) | alphabet.indexOf(char);
    bits += 5;
    if (bits >= 8) { bits -= 8; bytes.push((buffer >>> bits) & 255); }
  }
  const counter = Buffer.alloc(8);
  counter.writeBigUInt64BE(BigInt(Math.floor(Date.now() / 30000)));
  const digest = crypto.createHmac("sha1", Buffer.from(bytes)).update(counter).digest();
  const offset = digest[digest.length - 1] & 15;
  return String((digest.readUInt32BE(offset) & 0x7fffffff) % 1000000).padStart(6, "0");
}

const rejected = code => error => error && error.code === code;
const badCode = value => value === "000000" ? "000001" : "000000";
const priorMigrations = ["V1__initial_schema.sql", "V2__verified_email_and_phone_login.sql",
  "V3__expand_account_status_for_email_verification.sql", "V4__profile_metadata_avatar_and_multi_device.sql",
  "V5__six_digit_password_reset_codes.sql", "V6__durable_email_otp_outbox.sql",
  "V7__conversation_key_epochs_and_device_approval.sql", "V8__device_approximate_location.sql",
  "V9__authenticator_mfa.sql", "V10__single_device_switch_policy.sql",
  "V14__account_ecdh_key_and_qr_device_switch.sql", "V15__device_push_tokens.sql",
  "V20__pending_registration_without_device.sql", "V22__device_switch_qr_authorization.sql"];

async function applyMigrations(client, names) {
  for (const name of names) {
    let sql = fs.readFileSync(path.join(__dirname, "../src/main/resources/db/migration", name), "utf8");
    if (name.startsWith("V10")) sql = sql.replace("TRUNCATE TABLE user_accounts CASCADE;", "");
    await client.query(sql);
  }
}

test("password change requires a session-bound, single-use email or TOTP challenge", async () => {
  const pool = new Pool(localDatabaseConfig());
  const client = await pool.connect();
  const schema = `chatapp_password_test_${crypto.randomBytes(8).toString("hex")}`;
  try {
    await client.query("BEGIN");
    await client.query(`CREATE SCHEMA "${schema}"`);
    await client.query(`SET LOCAL search_path TO "${schema}"`);
    assert.equal((await client.query("SELECT current_schema() AS name")).rows[0].name, schema);
    await applyMigrations(client, priorMigrations);

    let fixtureNumber = 0;
    async function createActor() {
      const userId = crypto.randomUUID(), deviceId = crypto.randomUUID(), sessionId = crypto.randomUUID();
      const accessToken = crypto.randomBytes(32).toString("base64url");
      const index = ++fixtureNumber;
      const oldHash = await argon2.hash("FixtureOldPassword1!");
      await client.query("INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) " +
        "VALUES($1,$2,$3,'Fixture',$4,'ACTIVE')", [userId, `fixture${index}@example.invalid`, `fixture${index}`, oldHash]);
      await client.query("INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature," +
        "fingerprint,key_version,device_status) VALUES($1,$2,'fixture',$3,$3,$3,$4,1,'ACTIVE')",
      [deviceId, userId, Buffer.from("fixture"), `fixture-${deviceId}`]);
      await client.query("INSERT INTO auth_sessions(id,user_id,device_id,access_token_hash,refresh_token_hash," +
        "access_expires_at,refresh_expires_at) VALUES($1,$2,$3,$4,$5,now()+interval '1 hour',now()+interval '1 day')",
      [sessionId, userId, deviceId, hashToken(accessToken), crypto.randomBytes(32)]);
      return { userId, deviceId, sessionId, accessToken };
    }

    const actor = await createActor();
    await client.query(fs.readFileSync(path.join(__dirname, "../src/main/resources/db/migration/V23__password_change_otp.sql"), "utf8"));
    assert.equal((await client.query("SELECT count(*)::int AS n FROM user_accounts")).rows[0].n, 1);
    let savepoint = 0;
    const db = {
      query: (...args) => client.query(...args),
      tx: async callback => {
        const name = `password_test_${++savepoint}`;
        await client.query(`SAVEPOINT ${name}`);
        try {
          const result = await callback(client);
          await client.query(`RELEASE SAVEPOINT ${name}`);
          return result;
        } catch (error) {
          await client.query(`ROLLBACK TO SAVEPOINT ${name}`);
          await client.query(`RELEASE SAVEPOINT ${name}`);
          throw error;
        }
      },
    };
    const auth = new AuthService(db);
    const newPassword = "FixtureNewPassword2!";
    const challenge = await auth.startPasswordChange(actor);
    assert.equal(challenge.method, "EMAIL");
    const queued = await client.query("SELECT o.*,q.email_code_id FROM email_otp_outbox o " +
      "JOIN password_change_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [challenge.challengeId]);
    assert.equal(queued.rows[0].purpose, "PASSWORD_CHANGE");
    const code = decryptQueuedOtp(queued.rows[0].encrypted_code);
    await assert.rejects(auth.changePassword(actor, { currentPassword: "FixtureOldPassword1!", newPassword }),
      rejected("PASSWORD_CHANGE_OTP_REQUIRED"));
    await assert.rejects(auth.changePassword(actor, { challengeId: challenge.challengeId, newPassword }),
      rejected("PASSWORD_CHANGE_OTP_EXPIRED"));
    const otherSession = crypto.randomUUID();
    await client.query("INSERT INTO auth_sessions(id,user_id,device_id,access_token_hash,refresh_token_hash," +
      "access_expires_at,refresh_expires_at) VALUES($1,$2,$3,$4,$5,now()+interval '1 hour',now()+interval '1 day')",
    [otherSession, actor.userId, actor.deviceId, crypto.randomBytes(32), crypto.randomBytes(32)]);
    await assert.rejects(auth.verifyPasswordChange({ ...actor, sessionId: otherSession },
      { challengeId: challenge.challengeId, code }), rejected("PASSWORD_CHANGE_OTP_EXPIRED"));
    await assert.rejects(auth.verifyPasswordChange(actor, { challengeId: challenge.challengeId, code: badCode(code) }),
      rejected("PASSWORD_CHANGE_OTP_INVALID"));

    const worker = new EmailOtpOutboxWorker(db);
    const sent = [];
    worker.mailer.sendMail = async mail => sent.push(mail);
    const delivery = await worker.claimNext(new Date());
    assert.equal(delivery.purpose, "PASSWORD_CHANGE");
    await worker.deliver(delivery);
    assert.equal(sent.length, 1);
    assert.ok(sent[0].text.includes(code));
    worker.mailer.close();

    await auth.verifyPasswordChange(actor, { challengeId: challenge.challengeId, code });
    await auth.verifyPasswordChange(actor, { challengeId: challenge.challengeId, code });
    const issueSession = auth.issueSession.bind(auth);
    auth.issueSession = async () => { throw new Error("simulated session write failure"); };
    await assert.rejects(auth.changePassword(actor, { challengeId: challenge.challengeId, newPassword }),
      /simulated session write failure/);
    let state = await client.query("SELECT password_hash FROM user_accounts WHERE id=$1", [actor.userId]);
    assert.equal(await argon2.verify(state.rows[0].password_hash, "FixtureOldPassword1!"), true);
    assert.equal((await client.query("SELECT revoked_at FROM auth_sessions WHERE id=$1", [actor.sessionId])).rows[0].revoked_at, null);
    assert.equal((await client.query("SELECT consumed_at FROM password_change_challenges WHERE id=$1", [challenge.challengeId])).rows[0].consumed_at, null);
    auth.issueSession = issueSession;
    const renewed = await auth.changePassword(actor, { challengeId: challenge.challengeId, newPassword });
    state = await client.query("SELECT password_hash FROM user_accounts WHERE id=$1", [actor.userId]);
    assert.equal(await argon2.verify(state.rows[0].password_hash, newPassword), true);
    assert.equal((await client.query("SELECT count(*)::int AS n FROM auth_sessions WHERE user_id=$1 AND revoked_at IS NULL", [actor.userId])).rows[0].n, 1);
    const renewedRow = await client.query("SELECT id FROM auth_sessions WHERE access_token_hash=$1", [hashToken(renewed.accessToken)]);
    const renewedActor = { ...actor, sessionId: renewedRow.rows[0].id };
    await assert.rejects(auth.changePassword(renewedActor, { challengeId: challenge.challengeId, newPassword }),
      rejected("PASSWORD_CHANGE_OTP_EXPIRED"));

    const limited = await createActor();
    const limitedChallenge = await auth.startPasswordChange(limited);
    const limitedRow = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
      "JOIN password_change_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [limitedChallenge.challengeId]);
    const limitedCode = decryptQueuedOtp(limitedRow.rows[0].encrypted_code);
    for (let i = 0; i < 5; i++) {
      await assert.rejects(auth.verifyPasswordChange(limited, { challengeId: limitedChallenge.challengeId, code: badCode(limitedCode) }),
        rejected("PASSWORD_CHANGE_OTP_INVALID"));
    }
    await assert.rejects(auth.verifyPasswordChange(limited, { challengeId: limitedChallenge.challengeId, code: limitedCode }),
      rejected("PASSWORD_CHANGE_OTP_EXPIRED"));
    for (let i = 0; i < 4; i++) await auth.startPasswordChange(limited);
    await assert.rejects(auth.startPasswordChange(limited), rejected("PASSWORD_CHANGE_RATE_LIMITED"));

    const cancelledActor = await createActor();
    const cancelled = await auth.startPasswordChange(cancelledActor);
    await auth.cancelPasswordChange(cancelledActor, { challengeId: cancelled.challengeId });
    await assert.rejects(auth.verifyPasswordChange(cancelledActor, { challengeId: cancelled.challengeId, code: "000000" }),
      rejected("PASSWORD_CHANGE_OTP_EXPIRED"));
    assert.equal((await client.query("SELECT status FROM email_otp_outbox WHERE user_id=$1 AND purpose='PASSWORD_CHANGE'", [cancelledActor.userId])).rows[0].status, "CANCELLED");

    const expiredActor = await createActor();
    const expired = await auth.startPasswordChange(expiredActor);
    await client.query("UPDATE password_change_challenges SET created_at=now()-interval '2 minutes'," +
      "expires_at=now()-interval '1 minute' WHERE id=$1", [expired.challengeId]);
    await assert.rejects(auth.verifyPasswordChange(expiredActor, { challengeId: expired.challengeId, code: "000000" }),
      rejected("PASSWORD_CHANGE_OTP_EXPIRED"));

    const changedMethodActor = await createActor();
    const changedMethod = await auth.startPasswordChange(changedMethodActor);
    const changedCodeRow = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
      "JOIN password_change_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [changedMethod.challengeId]);
    const changedCode = decryptQueuedOtp(changedCodeRow.rows[0].encrypted_code);
    await auth.verifyPasswordChange(changedMethodActor, { challengeId: changedMethod.challengeId, code: changedCode });
    const changedSecret = encryptTotpSecret(changedMethodActor.userId, "JBSWY3DPEHPK3PXP");
    await client.query("INSERT INTO user_totp_credentials(user_id,status,secret_nonce,encrypted_secret,enabled_at) " +
      "VALUES($1,'ENABLED',$2,$3,now())", [changedMethodActor.userId, changedSecret.nonce, changedSecret.ciphertext]);
    await assert.rejects(auth.changePassword(changedMethodActor, { challengeId: changedMethod.challengeId, newPassword }),
      rejected("PASSWORD_CHANGE_OTP_EXPIRED"));

    const totpActor = await createActor();
    const secret = "JBSWY3DPEHPK3PXP";
    const encrypted = encryptTotpSecret(totpActor.userId, secret);
    await client.query("INSERT INTO user_totp_credentials(user_id,status,secret_nonce,encrypted_secret,enabled_at) " +
      "VALUES($1,'ENABLED',$2,$3,now())", [totpActor.userId, encrypted.nonce, encrypted.ciphertext]);
    const totpChallenge = await auth.startPasswordChange(totpActor);
    assert.equal(totpChallenge.method, "TOTP");
    assert.equal((await client.query("SELECT count(*)::int AS n FROM email_otp_outbox WHERE user_id=$1", [totpActor.userId])).rows[0].n, 0);
    const totpCode = totp(secret);
    await assert.rejects(auth.verifyPasswordChange(totpActor, { challengeId: totpChallenge.challengeId, code: badCode(totpCode) }),
      rejected("PASSWORD_CHANGE_OTP_INVALID"));
    await auth.verifyPasswordChange(totpActor, { challengeId: totpChallenge.challengeId, code: totpCode });
    const replay = await auth.startPasswordChange(totpActor);
    await assert.rejects(auth.verifyPasswordChange(totpActor, { challengeId: replay.challengeId, code: totpCode }),
      rejected("PASSWORD_CHANGE_OTP_INVALID"));
    await assert.rejects(auth.startPasswordChange({ ...totpActor, switchRequestId: crypto.randomUUID() }),
      rejected("PASSWORD_CHANGE_ACTIVE_SESSION_REQUIRED"));
    const guard = new AuthGuard(auth);
    assert.equal(guard.allowedDeviceSwitchRequest({ method: "POST", path: "/v1/auth/password/change/start" },
      { ...totpActor, switchRequestId: crypto.randomUUID() }), false);

    // Exercise the actual Nest routes, validation and AuthGuard against the isolated PostgreSQL schema.
    const httpActor = await createActor();
    class PasswordChangeTestModule { }
    Module({ controllers: [AuthController], providers: [{ provide: AuthService, useValue: auth }, AuthGuard] })(PasswordChangeTestModule);
    const app = await NestFactory.create(PasswordChangeTestModule, { logger: false });
    app.useGlobalPipes(new ValidationPipe({ transform: true, whitelist: true, forbidNonWhitelisted: false }));
    app.useGlobalFilters(new ApiExceptionFilter());
    try {
      await app.listen(0, "127.0.0.1");
      const origin = `http://127.0.0.1:${app.getHttpServer().address().port}`;
      const post = (route, body, token) => fetch(origin + route, {
        method: "POST",
        headers: { "content-type": "application/json", ...(token ? { authorization: `Bearer ${token}` } : {}) },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
      assert.equal((await post("/v1/auth/password/change/start")).status, 401);
      const legacy = await post("/v1/auth/password/change",
        { currentPassword: "FixtureOldPassword1!", newPassword }, httpActor.accessToken);
      assert.equal(legacy.status, 409);
      assert.equal((await legacy.json()).code, "PASSWORD_CHANGE_OTP_REQUIRED");
      const startedResponse = await post("/v1/auth/password/change/start", undefined, httpActor.accessToken);
      assert.equal(startedResponse.status, 200);
      const started = await startedResponse.json();
      assert.equal(started.method, "EMAIL");
      assert.equal((await post("/v1/auth/password/change/verify",
        { challengeId: started.challengeId, code: "123" }, httpActor.accessToken)).status, 400);
      const httpCodeRow = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
        "JOIN password_change_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [started.challengeId]);
      const httpCode = decryptQueuedOtp(httpCodeRow.rows[0].encrypted_code);
      const verifiedResponse = await post("/v1/auth/password/change/verify",
        { challengeId: started.challengeId, code: httpCode }, httpActor.accessToken);
      assert.equal(verifiedResponse.status, 204);
      assert.equal((await post("/v1/auth/password/change",
        { challengeId: started.challengeId, newPassword: "short" }, httpActor.accessToken)).status, 400);
      const changedResponse = await post("/v1/auth/password/change",
        { challengeId: started.challengeId, newPassword }, httpActor.accessToken);
      assert.equal(changedResponse.status, 200);
      const changedSession = await changedResponse.json();
      assert.ok(changedSession.accessToken && changedSession.refreshToken);
      assert.equal((await post("/v1/auth/password/change/start", undefined, httpActor.accessToken)).status, 401);
      assert.equal((await post("/v1/auth/password/change/start", undefined, changedSession.accessToken)).status, 200);
    } finally {
      await app.close();
    }
  } finally {
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});

test("only one concurrent password change can consume a verified challenge", async () => {
  const pool = new Pool(localDatabaseConfig());
  const admin = await pool.connect();
  const schema = `chatapp_pw_race_${crypto.randomBytes(8).toString("hex")}`;
  if (!/^chatapp_pw_race_[0-9a-f]{16}$/.test(schema)) throw Error("Unexpected test schema name.");
  let created = false;
  try {
    await admin.query(`CREATE SCHEMA "${schema}"`);
    created = true;
    await admin.query(`SET search_path TO "${schema}"`);
    assert.equal((await admin.query("SELECT current_schema() AS name")).rows[0].name, schema);
    await applyMigrations(admin, [...priorMigrations, "V23__password_change_otp.sql"]);
    const userId = crypto.randomUUID(), deviceId = crypto.randomUUID(), sessionId = crypto.randomUUID();
    const actor = { userId, deviceId, sessionId };
    await admin.query("INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) " +
      "VALUES($1,'race@example.invalid','racefixture','Fixture',$2,'ACTIVE')",
    [userId, await argon2.hash("FixtureOldPassword1!")]);
    await admin.query("INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature," +
      "fingerprint,key_version,device_status) VALUES($1,$2,'fixture',$3,$3,$3,$4,1,'ACTIVE')",
    [deviceId, userId, Buffer.from("fixture"), `fixture-${deviceId}`]);
    await admin.query("INSERT INTO auth_sessions(id,user_id,device_id,access_token_hash,refresh_token_hash," +
      "access_expires_at,refresh_expires_at) VALUES($1,$2,$3,$4,$5,now()+interval '1 hour',now()+interval '1 day')",
    [sessionId, userId, deviceId, crypto.randomBytes(32), crypto.randomBytes(32)]);
    const db = {
      tx: async callback => {
        const connection = await pool.connect();
        try {
          await connection.query("BEGIN");
          await connection.query(`SET LOCAL search_path TO "${schema}"`);
          const result = await callback(connection);
          await connection.query("COMMIT");
          return result;
        } catch (error) {
          await connection.query("ROLLBACK");
          throw error;
        } finally { connection.release(); }
      },
    };
    const auth = new AuthService(db);
    const challenge = await auth.startPasswordChange(actor);
    const queued = await admin.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
      "JOIN password_change_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [challenge.challengeId]);
    await auth.verifyPasswordChange(actor, { challengeId: challenge.challengeId, code: decryptQueuedOtp(queued.rows[0].encrypted_code) });
    const outcomes = await Promise.allSettled([
      auth.changePassword(actor, { challengeId: challenge.challengeId, newPassword: "FixtureRacePasswordA1!" }),
      auth.changePassword(actor, { challengeId: challenge.challengeId, newPassword: "FixtureRacePasswordB1!" }),
    ]);
    assert.equal(outcomes.filter(item => item.status === "fulfilled").length, 1);
    const failure = outcomes.find(item => item.status === "rejected");
    assert.equal(failure.reason.code, "AUTHENTICATION_REQUIRED");
    assert.equal((await admin.query("SELECT count(*)::int AS n FROM auth_sessions WHERE user_id=$1 AND revoked_at IS NULL", [userId])).rows[0].n, 1);
    assert.notEqual((await admin.query("SELECT consumed_at FROM password_change_challenges WHERE id=$1", [challenge.challengeId])).rows[0].consumed_at, null);
  } finally {
    await admin.query("RESET search_path");
    if (created) await admin.query(`DROP SCHEMA "${schema}" CASCADE`);
    admin.release();
    await pool.end();
  }
});
