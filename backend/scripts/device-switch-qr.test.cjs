"use strict";

// Local PostgreSQL, isolated schema and a rolled-back transaction; no existing account is touched.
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
const { AuthService, AuthGuard, decryptQueuedOtp } = require("../src/auth.service.ts");
const { EmailOtpOutboxWorker } = require("../src/otp-outbox.ts");
const { encryptTotpSecret } = require("../src/totp.ts");
const { ProfileService } = require("../src/profiles.ts");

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
  const number = digest.readUInt32BE(offset) & 0x7fffffff;
  return String(number % 1000000).padStart(6, "0");
}

const rejected = code => error => error && error.code === code;

test("OTP-gated QR authorization binds a single source session and target request", async () => {
  const pool = new Pool(localDatabaseConfig());
  const client = await pool.connect();
  const schema = `chatapp_switch_test_${crypto.randomBytes(8).toString("hex")}`;
  const user = crypto.randomUUID(), source = crypto.randomUUID(), target = crypto.randomUUID();
  const sessionId = crypto.randomUUID(), otherSessionId = crypto.randomUUID(), requestId = crypto.randomUUID();
  try {
    await client.query("BEGIN");
    await client.query(`CREATE SCHEMA "${schema}"`);
    await client.query(`SET LOCAL search_path TO "${schema}"`);
    assert.equal((await client.query("SELECT current_schema() AS name")).rows[0].name, schema);
    for (const file of ["V1__initial_schema.sql", "V2__verified_email_and_phone_login.sql",
      "V3__expand_account_status_for_email_verification.sql", "V4__profile_metadata_avatar_and_multi_device.sql",
      "V5__six_digit_password_reset_codes.sql", "V6__durable_email_otp_outbox.sql",
      "V7__conversation_key_epochs_and_device_approval.sql", "V8__device_approximate_location.sql",
      "V9__authenticator_mfa.sql", "V10__single_device_switch_policy.sql",
      "V14__account_ecdh_key_and_qr_device_switch.sql", "V15__device_push_tokens.sql",
      "V20__pending_registration_without_device.sql"]) {
      let sql = fs.readFileSync(path.join(__dirname, "../src/main/resources/db/migration", file), "utf8");
      // V10's historical reset is intentionally not executed, even in the isolated test schema.
      if (file.startsWith("V10")) sql = sql.replace("TRUNCATE TABLE user_accounts CASCADE;", "");
      await client.query(sql);
    }
    await client.query("INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) " +
      "VALUES($1,'switch@fixture.invalid','switchfixture','Fixture','fixture','ACTIVE')", [user]);
    for (const [id, status] of [[source, "ACTIVE"], [target, "PENDING_SYNC"]]) {
      await client.query("INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature," +
        "fingerprint,key_version,device_status) VALUES($1,$2,'fixture',$3,$3,$3,$4,1,$5)",
      [id, user, Buffer.from("fixture"), `fixture-${id}`, status]);
    }
    for (const id of [sessionId, otherSessionId]) {
      await client.query("INSERT INTO auth_sessions(id,user_id,device_id,access_token_hash,refresh_token_hash," +
        "access_expires_at,refresh_expires_at) VALUES($1,$2,$3,$4,$5,now()+interval '1 hour',now()+interval '1 day')",
      [id, user, source, crypto.randomBytes(32), crypto.randomBytes(32)]);
    }
    // Apply V22 to a populated prior schema and check the account survives.
    await client.query(fs.readFileSync(path.join(__dirname, "../src/main/resources/db/migration/V22__device_switch_qr_authorization.sql"), "utf8"));
    assert.equal((await client.query("SELECT count(*)::int AS n FROM user_accounts")).rows[0].n, 1);
    const db = { query: (...args) => client.query(...args), tx: callback => callback(client) };
    const auth = new AuthService(db);
    const profiles = new ProfileService(db, {}, {});
    const actor = { userId: user, deviceId: source, sessionId };
    const targetActor = { userId: user, deviceId: target, sessionId: `device-switch:${requestId}`, switchRequestId: requestId };
    const attemptChallenge = await auth.startDeviceSwitchQr(actor);
    const attemptCodeRow = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
      "JOIN device_switch_qr_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [attemptChallenge.challengeId]);
    const attemptCode = decryptQueuedOtp(attemptCodeRow.rows[0].encrypted_code);
    const invalidAttempt = attemptCode === "000000" ? "000001" : "000000";
    for (let attempt = 0; attempt < 5; attempt++) {
      await assert.rejects(auth.verifyDeviceSwitchQr(actor,
        { challengeId: attemptChallenge.challengeId, code: invalidAttempt }), rejected("DEVICE_SWITCH_OTP_INVALID"));
    }
    await assert.rejects(auth.verifyDeviceSwitchQr(actor,
      { challengeId: attemptChallenge.challengeId, code: attemptCode }), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    const emailChallenge = await auth.startDeviceSwitchQr(actor);
    assert.equal(emailChallenge.method, "EMAIL");
    const outbox = await client.query("SELECT o.*, q.email_code_id FROM email_otp_outbox o " +
      "JOIN device_switch_qr_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [emailChallenge.challengeId]);
    assert.equal(outbox.rows[0].purpose, "DEVICE_SWITCH");
    const emailCode = decryptQueuedOtp(outbox.rows[0].encrypted_code);
    const wrong = emailCode === "000000" ? "000001" : "000000";
    const token = crypto.randomBytes(32).toString("base64url");
    await assert.rejects(auth.registerDeviceSwitchQr(actor, { challengeId: emailChallenge.challengeId, token }), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    await assert.rejects(auth.verifyDeviceSwitchQr(actor, { challengeId: emailChallenge.challengeId, code: wrong }), rejected("DEVICE_SWITCH_OTP_INVALID"));
    await assert.rejects(auth.verifyDeviceSwitchQr({ ...actor, sessionId: otherSessionId },
      { challengeId: emailChallenge.challengeId, code: emailCode }), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    const worker = new EmailOtpOutboxWorker(db);
    const sent = [];
    worker.mailer.sendMail = async mail => sent.push(mail);
    const delivery = await worker.claimNext(new Date());
    assert.equal(delivery.id, outbox.rows[0].id);
    assert.equal(delivery.purpose, "DEVICE_SWITCH");
    await worker.deliver(delivery);
    assert.equal(sent[0].to, "switch@fixture.invalid");
    assert.match(sent[0].text, /chuyển đổi thiết bị/);
    assert.ok(sent[0].text.includes(emailCode));
    worker.mailer.close();
    await auth.verifyDeviceSwitchQr(actor, { challengeId: emailChallenge.challengeId, code: emailCode });
    await assert.rejects(auth.verifyDeviceSwitchQr(actor, { challengeId: emailChallenge.challengeId, code: emailCode }), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    const registered = await auth.registerDeviceSwitchQr(actor, { challengeId: emailChallenge.challengeId, token });
    assert.ok(Date.parse(registered.expiresAt) > Date.now());
    assert.equal((await auth.sourceDeviceSwitchQrStatus(actor, emailChallenge.challengeId)).requestId, null);
    await assert.rejects(auth.reauthenticateDeviceSwitch(actor, { targetDeviceId: target, currentPassword: "anything" }), rejected("DEVICE_SWITCH_OTP_REQUIRED"));

    await client.query("INSERT INTO device_switch_requests(id,user_id,source_device_id,target_device_id,status,expires_at) " +
      "VALUES($1,$2,$3,$4,'WAITING_SOURCE_APPROVAL',now()+interval '1 hour')", [requestId, user, source, target]);
    await assert.rejects(profiles.approveDeviceSync(actor, target, { conversationKeys: [] }),
      rejected("DEVICE_SWITCH_REQUEST_NOT_FOUND"));
    await assert.rejects(auth.claimDeviceSwitchQr(targetActor, crypto.randomBytes(32).toString("base64url")), rejected("DEVICE_SWITCH_QR_INVALID"));
    await auth.claimDeviceSwitchQr(targetActor, token);
    await auth.claimDeviceSwitchQr(targetActor, token); // A retry must not change the target.
    await assert.rejects(profiles.approveDeviceSync({ ...actor, sessionId: otherSessionId }, target,
      { conversationKeys: [] }), rejected("DEVICE_SWITCH_REQUEST_NOT_FOUND"));
    assert.equal((await auth.sourceDeviceSwitchQrStatus(actor, emailChallenge.challengeId)).requestId, requestId);
    assert.equal((await auth.receiveDeviceSwitchQrEnvelope(targetActor)).envelope, null);
    const payload = JSON.stringify({ requestId, targetDeviceId: target, salt: crypto.randomBytes(32).toString("base64url"),
      nonce: crypto.randomBytes(12).toString("base64url"), ciphertext: crypto.randomBytes(48).toString("base64url"),
      signature: crypto.randomBytes(70).toString("base64url") });
    await assert.rejects(auth.submitDeviceSwitchQrEnvelope(actor,
      { challengeId: emailChallenge.challengeId, envelope: '{"privateKey":"secret"}' }), rejected("DEVICE_SWITCH_QR_ENVELOPE_INVALID"));
    await assert.rejects(auth.submitDeviceSwitchQrEnvelope({ ...actor, sessionId: otherSessionId },
      { challengeId: emailChallenge.challengeId, envelope: payload }), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    await auth.submitDeviceSwitchQrEnvelope(actor, { challengeId: emailChallenge.challengeId, envelope: payload });
    assert.equal((await auth.receiveDeviceSwitchQrEnvelope(targetActor)).envelope, payload);
    assert.equal((await auth.sourceDeviceSwitchQrStatus(actor, emailChallenge.challengeId)).envelopeReady, true);
    const accountKey = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
    const accountPublic = accountKey.publicKey.export({ format: "der", type: "spki" });
    await client.query("UPDATE user_accounts SET account_ecdh_public_key=$1,account_ecdh_key_version=1, " +
      "account_ecdh_signature=$2,account_ecdh_signing_public_key=$1,account_ecdh_signer_device_id=$3 WHERE id=$4",
    [accountPublic, Buffer.from("fixture-signature"), source, user]);
    const proofPayload = Buffer.from(`chatapp-v1|device-switch-account-key-proof|${requestId}|${user}|${target}`);
    const incorrect = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
    await assert.rejects(auth.confirmDeviceSwitchAccountKey(targetActor, {
      signature: crypto.sign("sha256", proofPayload, incorrect.privateKey).toString("base64url"),
    }), rejected("DEVICE_SWITCH_ACCOUNT_KEY_PROOF_INVALID"));
    await auth.confirmDeviceSwitchAccountKey(targetActor, {
      signature: crypto.sign("sha256", proofPayload, accountKey.privateKey).toString("base64url"),
    });
    await client.query("UPDATE device_switch_qr_challenges SET expires_at=now()-interval '1 second' WHERE id=$1",
      [emailChallenge.challengeId]);
    assert.equal((await auth.sourceDeviceSwitchQrStatus(actor, emailChallenge.challengeId)).requestId, requestId);
    await profiles.approveDeviceSync(actor, target, { conversationKeys: [] });
    await assert.rejects(profiles.saveLegacyDeviceSyncEnvelopes({ ...actor, sessionId: otherSessionId }, target,
      { messageEnvelopes: [], attachmentEnvelopes: [] }), rejected("DEVICE_SWITCH_REQUEST_NOT_FOUND"));
    await assert.rejects(profiles.completeDeviceSync({ ...actor, sessionId: otherSessionId }, target),
      rejected("DEVICE_SWITCH_REQUEST_NOT_FOUND"));
    await profiles.completeDeviceSync(actor, target);
    assert.equal((await client.query("SELECT status FROM device_switch_requests WHERE id=$1", [requestId])).rows[0].status, "KEYS_READY");
    await auth.cancelDeviceSwitchQr(actor, emailChallenge.challengeId);
    assert.equal((await client.query("SELECT status FROM device_switch_requests WHERE id=$1", [requestId])).rows[0].status, "REJECTED");
    await assert.rejects(auth.receiveDeviceSwitchQrEnvelope(targetActor), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    await assert.rejects(auth.confirmDeviceSwitchAccountKey(targetActor, {
      signature: crypto.sign("sha256", proofPayload, accountKey.privateKey).toString("base64url"),
    }), rejected("DEVICE_SWITCH_ACCOUNT_KEY_NOT_READY"));
    const guard = new AuthGuard(auth);
    assert.equal(guard.allowedDeviceSwitchRequest({ method: "POST", path: "/v1/auth/device-switch/qr/claim" }, targetActor), true);
    assert.equal(guard.allowedDeviceSwitchRequest({ method: "POST", path: "/v1/auth/device-switch/account-key-proof" }, targetActor), true);
    assert.equal(guard.allowedDeviceSwitchRequest({ method: "POST", path: "/v1/auth/device-switch/qr/register" }, targetActor), false);

    const secret = "JBSWY3DPEHPK3PXP";
    const encrypted = encryptTotpSecret(user, secret);
    await client.query("INSERT INTO user_totp_credentials(user_id,status,secret_nonce,encrypted_secret,enabled_at) " +
      "VALUES($1,'ENABLED',$2,$3,now())", [user, encrypted.nonce, encrypted.ciphertext]);
    const totpChallenge = await auth.startDeviceSwitchQr(actor);
    assert.equal(totpChallenge.method, "TOTP");
    const validTotp = totp(secret);
    const wrongTotp = validTotp === "000000" ? "000001" : "000000";
    await assert.rejects(auth.verifyDeviceSwitchQr(actor, { challengeId: totpChallenge.challengeId, code: wrongTotp }), rejected("DEVICE_SWITCH_OTP_INVALID"));
    await auth.verifyDeviceSwitchQr(actor, { challengeId: totpChallenge.challengeId, code: validTotp });
    const replayChallenge = await auth.startDeviceSwitchQr(actor);
    await assert.rejects(auth.verifyDeviceSwitchQr(actor, { challengeId: replayChallenge.challengeId, code: validTotp }), rejected("DEVICE_SWITCH_OTP_INVALID"));

    // Complete an independent email-authorized switch, including source revocation and target activation.
    await client.query("DELETE FROM user_totp_credentials WHERE user_id=$1", [user]);
    const cancelledChallenge = await auth.startDeviceSwitchQr(actor);
    const cancelledCodeRow = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
      "JOIN device_switch_qr_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [cancelledChallenge.challengeId]);
    await auth.verifyDeviceSwitchQr(actor, { challengeId: cancelledChallenge.challengeId,
      code: decryptQueuedOtp(cancelledCodeRow.rows[0].encrypted_code) });
    const cancelledToken = crypto.randomBytes(32).toString("base64url");
    await auth.registerDeviceSwitchQr(actor, { challengeId: cancelledChallenge.challengeId, token: cancelledToken });
    const cancelledRequestId = crypto.randomUUID();
    const cancelledActor = { ...targetActor, switchRequestId: cancelledRequestId, sessionId: `device-switch:${cancelledRequestId}` };
    await client.query("INSERT INTO device_switch_requests(id,user_id,source_device_id,target_device_id,status,expires_at) " +
      "VALUES($1,$2,$3,$4,'WAITING_SOURCE_APPROVAL',now()+interval '1 hour')", [cancelledRequestId, user, source, target]);
    await auth.claimDeviceSwitchQr(cancelledActor, cancelledToken);
    assert.equal((await auth.sourceDeviceSwitchQrStatus(actor, cancelledChallenge.challengeId)).targetUnavailable, false);
    await auth.cancelDeviceSwitch(cancelledActor);
    assert.equal((await auth.sourceDeviceSwitchQrStatus(actor, cancelledChallenge.challengeId)).targetUnavailable, true);
    const expiredChallenge = await auth.startDeviceSwitchQr(actor);
    const expiredCodeRow = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
      "JOIN device_switch_qr_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [expiredChallenge.challengeId]);
    await auth.verifyDeviceSwitchQr(actor, { challengeId: expiredChallenge.challengeId,
      code: decryptQueuedOtp(expiredCodeRow.rows[0].encrypted_code) });
    const expiredToken = crypto.randomBytes(32).toString("base64url");
    await auth.registerDeviceSwitchQr(actor, { challengeId: expiredChallenge.challengeId, token: expiredToken });
    const expiredRequestId = crypto.randomUUID();
    const expiredActor = { ...targetActor, switchRequestId: expiredRequestId, sessionId: `device-switch:${expiredRequestId}` };
    await client.query("INSERT INTO device_switch_requests(id,user_id,source_device_id,target_device_id,status,expires_at) " +
      "VALUES($1,$2,$3,$4,'WAITING_SOURCE_APPROVAL',now()+interval '1 hour')", [expiredRequestId, user, source, target]);
    await auth.claimDeviceSwitchQr(expiredActor, expiredToken);
    await auth.submitDeviceSwitchQrEnvelope(actor, { challengeId: expiredChallenge.challengeId,
      envelope: JSON.stringify({ ...JSON.parse(payload), requestId: expiredRequestId }) });
    await client.query("UPDATE device_switch_qr_challenges SET expires_at=now()-interval '1 second' WHERE id=$1",
      [expiredChallenge.challengeId]);
    await assert.rejects(auth.receiveDeviceSwitchQrEnvelope(expiredActor), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    await assert.rejects(auth.registerDeviceSwitchQr(actor,
      { challengeId: expiredChallenge.challengeId, token: crypto.randomBytes(32).toString("base64url") }), rejected("DEVICE_SWITCH_QR_EXPIRED"));
    const lastChallenge = await auth.startDeviceSwitchQr(actor);
    assert.equal((await client.query("SELECT status FROM device_switch_requests WHERE id=$1", [expiredRequestId])).rows[0].status, "REJECTED");
    const expiredState = await client.query("SELECT cancelled_at,encrypted_key_envelope FROM device_switch_qr_challenges WHERE id=$1",
      [expiredChallenge.challengeId]);
    assert.ok(expiredState.rows[0].cancelled_at);
    assert.equal(expiredState.rows[0].encrypted_key_envelope, null);
    const lastCodeRow = await client.query("SELECT o.encrypted_code FROM email_otp_outbox o " +
      "JOIN device_switch_qr_challenges q ON q.email_code_id=o.email_verification_code_id WHERE q.id=$1", [lastChallenge.challengeId]);
    await auth.verifyDeviceSwitchQr(actor, { challengeId: lastChallenge.challengeId,
      code: decryptQueuedOtp(lastCodeRow.rows[0].encrypted_code) });
    const lastToken = crypto.randomBytes(32).toString("base64url");
    await auth.registerDeviceSwitchQr(actor, { challengeId: lastChallenge.challengeId, token: lastToken });
    const lastRequestId = crypto.randomUUID();
    const lastTargetActor = { ...targetActor, switchRequestId: lastRequestId, sessionId: `device-switch:${lastRequestId}` };
    await client.query("INSERT INTO device_switch_requests(id,user_id,source_device_id,target_device_id,status,expires_at) " +
      "VALUES($1,$2,$3,$4,'WAITING_SOURCE_APPROVAL',now()+interval '1 hour')", [lastRequestId, user, source, target]);
    await assert.rejects(auth.claimDeviceSwitchQr({ ...lastTargetActor, deviceId: source }, lastToken), rejected("DEVICE_SWITCH_QR_INVALID"));
    await auth.claimDeviceSwitchQr(lastTargetActor, lastToken);
    const lastPayload = JSON.stringify({ ...JSON.parse(payload), requestId: lastRequestId });
    await auth.submitDeviceSwitchQrEnvelope(actor, { challengeId: lastChallenge.challengeId, envelope: lastPayload });
    const lastProofPayload = Buffer.from(`chatapp-v1|device-switch-account-key-proof|${lastRequestId}|${user}|${target}`);
    await auth.confirmDeviceSwitchAccountKey(lastTargetActor, {
      signature: crypto.sign("sha256", lastProofPayload, accountKey.privateKey).toString("base64url"),
    });
    await profiles.approveDeviceSync(actor, target, { conversationKeys: [] });

    // Reproduce a transferred history with one missing target acknowledgement.
    // Source and target already have both encrypted key envelopes.
    const conversations = [crypto.randomUUID(), crypto.randomUUID()];
    for (const [index, conversationId] of conversations.entries()) {
      const peer = crypto.randomUUID();
      await client.query("INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) " +
        "VALUES($1,$2,$3,'Fixture','fixture','ACTIVE')", [peer, `switch-peer-${index}@fixture.invalid`, `switchpeer${index}`]);
      await client.query("INSERT INTO conversations(id,conversation_type,owner_user_id,direct_user_low_id,direct_user_high_id) " +
        "VALUES($1,'DIRECT',$2,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid))", [conversationId, user, peer]);
      await client.query("INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) " +
        "VALUES($1,$2,'MEMBER',1)", [conversationId, user]);
      await client.query("INSERT INTO conversation_key_epochs(conversation_id,membership_version,epoch_id,created_by_device_id) " +
        "VALUES($1,1,$2,$3)", [conversationId, crypto.randomUUID(), source]);
      for (const recipient of [source, target]) {
        await client.query("INSERT INTO conversation_key_envelopes(conversation_id,membership_version,recipient_device_id," +
          "sender_device_id,ephemeral_public_key,hkdf_salt,nonce,encrypted_conversation_key) " +
          "VALUES($1,1,$2,$3,$4,$4,$4,$4)", [conversationId, recipient, source, Buffer.from("fixture")]);
      }
      if (index === 0) await client.query("INSERT INTO conversation_key_acks(conversation_id,membership_version,device_id) " +
        "VALUES($1,1,$2)", [conversationId, target]);
    }
    await profiles.completeDeviceSync(actor, target);
    await assert.rejects(auth.completeDeviceSwitch(lastTargetActor, { history: [] }),
      rejected("DEVICE_SWITCH_KEYS_INCOMPLETE"));
    const waitingDevices = await client.query("SELECT id,device_status FROM devices WHERE id=ANY($1::uuid[])", [[source, target]]);
    assert.equal(waitingDevices.rows.find(row => row.id === source).device_status, "ACTIVE");
    assert.equal(waitingDevices.rows.find(row => row.id === target).device_status, "PENDING_SYNC");
    await client.query("INSERT INTO conversation_key_acks(conversation_id,membership_version,device_id) VALUES($1,1,$2)",
      [conversations[1], target]);
    const switched = await auth.completeDeviceSwitch(lastTargetActor, { history: [] });
    assert.equal(switched.userId, user);
    assert.equal(switched.deviceId, target);
    const devices = await client.query("SELECT id,device_status FROM devices WHERE id=ANY($1::uuid[])", [[source, target]]);
    assert.equal(devices.rows.find(row => row.id === source).device_status, "REVOKED");
    assert.equal(devices.rows.find(row => row.id === target).device_status, "ACTIVE");
    assert.equal((await client.query("SELECT count(*)::int AS n FROM auth_sessions WHERE device_id=$1 AND revoked_at IS NULL", [source])).rows[0].n, 0);
  } finally {
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});
