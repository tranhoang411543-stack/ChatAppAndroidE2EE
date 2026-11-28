"use strict";

// Run against the local PostgreSQL instance; fixtures are isolated in a rolled-back transaction.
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
  const source = fs.readFileSync(filename, "utf8");
  const compiled = ts.transpileModule(source, { compilerOptions: {
    target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS,
    experimentalDecorators: true, emitDecoratorMetadata: true,
  } });
  module._compile(compiled.outputText, filename);
};
const { ProfileService } = require("../src/profiles.ts");
const { ConversationService } = require("../src/conversations.ts");
const { AttachmentService } = require("../src/attachments.ts");
const { envelope, unwrap, packet, verifyMessage } = require("./seed-john-e2ee-demo.cjs");

function localDatabaseConfig() {
  const env = dotenv.parse(fs.readFileSync(path.join(__dirname, "../.env")));
  const raw = env.CHATAPP_DB_URL || "jdbc:postgresql://localhost:5434/chatapp";
  const url = new URL(raw.startsWith("jdbc:") ? raw.slice(5) : raw);
  if (!["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)
      || Number(url.port || 5432) !== 5434 || url.pathname !== "/chatapp"
      || (env.CHATAPP_PROFILE && env.CHATAPP_PROFILE !== "local")) {
    throw Error("This test requires the local chatapp database.");
  }
  url.username ||= env.CHATAPP_DB_USERNAME || env.POSTGRES_USER;
  url.password ||= env.CHATAPP_DB_PASSWORD || env.POSTGRES_PASSWORD;
  return { connectionString: url.toString(), connectionTimeoutMillis: 5000 };
}

test("search profiles and direct-message permissions follow current friendship state", async () => {
  const pool = new Pool(localDatabaseConfig());
  const client = await pool.connect();
  const suffix = crypto.randomBytes(4).toString("hex");
  const query = `fixture${suffix}`;
  const ids = Array.from({ length: 7 }, () => crypto.randomUUID());
  const [viewer, accepted, incoming, outgoing, stranger, blocked, unrelated] = ids;
  try {
    await client.query("BEGIN");
    for (let i = 0; i < ids.length; i++) {
      const name = i === 0 || i === 6 ? `other${suffix}${i}` : `${query} ${i}`;
      await client.query(
        "INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status,birth_date,gender) " +
        "VALUES($1,$2,$3,$4,'unusable-test-hash','ACTIVE','2000-01-02','MALE')",
        [ids[i], `s${suffix}${i}@chatapp.test`, `s${suffix}${i}`, name]);
    }
    for (const [peer, status, requester] of [
      [accepted, "ACCEPTED", viewer], [incoming, "PENDING", incoming],
      [outgoing, "PENDING", viewer], [blocked, "BLOCKED", viewer],
    ]) {
      await client.query(
        "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
        "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$4,$5)",
        [crypto.randomUUID(), viewer, peer, requester, status]);
    }
    const service = new ProfileService({ query: (...args) => client.query(...args) }, {}, {});
    const actor = { userId: viewer };
    const results = await service.search(actor, query);
    const byId = new Map(results.map(item => [item.id, item]));
    assert.deepEqual(new Set(byId.keys()), new Set([accepted, incoming, outgoing, stranger]));
    assert.equal(byId.get(accepted).friendshipStatus, "ACCEPTED");
    assert.equal(byId.get(incoming).friendshipStatus, "PENDING_INCOMING");
    assert.equal(byId.get(outgoing).friendshipStatus, "PENDING_OUTGOING");
    assert.equal(byId.get(stranger).friendshipStatus, "NONE");
    assert.equal(byId.get(outgoing).friendRequestSent, true);
    assert.equal(byId.get(incoming).friendRequestSent, false);
    for (const profile of results) {
      for (const privateField of ["birthDate", "gender", "email", "phoneE164", "bio"]) {
        assert.equal(Object.hasOwn(profile, privateField), false, privateField);
      }
    }
    for (const peer of [accepted, incoming, outgoing, stranger]) {
      const detail = await service.searchProfile(actor, peer, query);
      assert.equal(detail.id, peer);
      assert.equal(detail.birthDate, "2000-01-02");
      assert.equal(detail.gender, "MALE");
      assert.equal(detail.friendshipStatus, byId.get(peer).friendshipStatus);
      assert.equal(Object.hasOwn(detail, "email"), false);
      assert.equal(Object.hasOwn(detail, "phoneE164"), false);
      assert.equal(Object.hasOwn(detail, "bio"), false);
    }
    for (const peer of [accepted, incoming, outgoing]) {
      const detail = await service.contactProfile(actor, peer);
      assert.equal(detail.id, peer);
      assert.equal(detail.birthDate, "2000-01-02");
      assert.equal(detail.gender, "MALE");
      assert.equal(detail.friendshipStatus, byId.get(peer).friendshipStatus);
      for (const privateField of ["email", "phoneE164", "bio"]) {
        assert.equal(Object.hasOwn(detail, privateField), false, privateField);
      }
    }
    for (const peer of [viewer, stranger, blocked, unrelated, crypto.randomUUID()]) {
      await assert.rejects(service.contactProfile(actor, peer), error => error.code === "USER_NOT_FOUND");
    }
    await client.query("UPDATE user_accounts SET account_status='SUSPENDED' WHERE id=$1", [incoming]);
    await assert.rejects(service.contactProfile(actor, incoming), error => error.code === "USER_NOT_FOUND");
    await client.query("UPDATE user_accounts SET account_status='ACTIVE' WHERE id=$1", [incoming]);
    for (const status of ["CANCELLED", "REJECTED", "BLOCKED"]) {
      await client.query("UPDATE friendships SET friendship_status=$3 " +
        "WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)",
        [viewer, incoming, status]);
      await assert.rejects(service.contactProfile(actor, incoming), error => error.code === "USER_NOT_FOUND");
    }
    await client.query("UPDATE friendships SET friendship_status='PENDING' " +
      "WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)",
      [viewer, incoming]);
    await client.query("UPDATE user_accounts SET birth_date=NULL, gender=NULL WHERE id=$1", [stranger]);
    const missingDetails = await service.searchProfile(actor, stranger, query);
    assert.equal(missingDetails.birthDate, null);
    assert.equal(missingDetails.gender, null);
    await assert.rejects(service.searchProfile(actor, blocked, query));
    await assert.rejects(service.searchProfile(actor, unrelated, query));
    await assert.rejects(service.searchProfile(actor, stranger, "no-such-name"));
    const avatar = fs.readFileSync(path.join(__dirname, "demo-avatars/avatar-01.jpg"));
    const avatarHash = crypto.createHash("sha256").update(avatar).digest();
    for (const userId of [stranger, blocked]) {
      await client.query("INSERT INTO profile_avatars(user_id,content_type,image_bytes,byte_size,sha256) " +
        "VALUES($1,'image/jpeg',$2,$3,$4)", [userId, avatar, avatar.length, avatarHash]);
    }
    assert.deepEqual((await service.peerAvatar(actor, stranger, query)).imageBytes, avatar);
    await assert.rejects(service.peerAvatar(actor, stranger, "no-such-name"));
    await assert.rejects(service.peerAvatar(actor, blocked, query));
    const overflowUsers = Array.from({ length: 17 }, () => crypto.randomUUID());
    for (const [index, userId] of overflowUsers.entries()) {
      await client.query(
        "INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) " +
        "VALUES($1,$2,$3,$4,'unusable-test-hash','ACTIVE')",
        [userId, `z${suffix}${index}@chatapp.test`, `z${suffix}${String(index).padStart(2, "0")}`,
          `${query} extra ${index}`]);
    }
    assert.equal((await service.search(actor, query)).length, 20);
    await assert.rejects(service.searchProfile(actor, overflowUsers[16], query));
    await client.query("INSERT INTO profile_avatars(user_id,content_type,image_bytes,byte_size,sha256) " +
      "VALUES($1,'image/jpeg',$2,$3,$4)", [overflowUsers[16], avatar, avatar.length, avatarHash]);
    await assert.rejects(service.peerAvatar(actor, overflowUsers[16], query));
    await client.query("UPDATE friendships SET friendship_status='PENDING',requested_by_user_id=$3 " +
      "WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)",
      [viewer, accepted, accepted]);
    assert.equal((await service.searchProfile(actor, accepted, query)).friendshipStatus, "PENDING_INCOMING");
    assert.equal((await service.contactProfile(actor, accepted)).friendshipStatus, "PENDING_INCOMING");

    const deviceIds = [crypto.randomUUID(), crypto.randomUUID()];
    const agreementKeys = deviceIds.map(() => crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" }));
    for (const [index, userId] of [viewer, incoming].entries()) {
      const publicKey = agreementKeys[index].publicKey.export({ type: "spki", format: "der" });
      await client.query(
        "INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature,fingerprint,key_version,device_status) " +
        "VALUES($1,$2,'test',$3,$3,$3,$4,1,'ACTIVE')",
        [deviceIds[index], userId, publicKey, `fixture-${suffix}-${index}`]);
    }
    const conversationId = crypto.randomUUID();
    await client.query(
      "INSERT INTO conversations(id,conversation_type,owner_user_id,direct_user_low_id,direct_user_high_id) " +
      "VALUES($1,'DIRECT',$2,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid))",
      [conversationId, viewer, incoming]);
    for (const [index, userId] of [viewer, incoming].entries()) {
      await client.query(
        "INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) VALUES($1,$2,$3,1)",
        [conversationId, userId, index ? "MEMBER" : "OWNER"]);
    }
    const database = { tx: fn => fn(client), query: (...args) => client.query(...args) };
    const conversations = new ConversationService(database,
      { publishMessage: () => {} }, { enqueueNewMessage: async () => {} });
    const attachments = new AttachmentService(database, {});
    const deviceActor = { userId: viewer, deviceId: deviceIds[0] };
    const message = protocolVersion => ({ clientMessageId: crypto.randomUUID(), membershipVersion: 1,
      protocolVersion, packetKind: "TEXT", nonce: "", ciphertext: "", recipientEnvelopes: [] });
    const attachment = protocolVersion => ({ attachmentId: crypto.randomUUID(), membershipVersion: 1,
      protocolVersion, expectedSize: 1, expectedChunkCount: 1,
      ciphertextSha256: Buffer.alloc(32).toString("base64url"), recipientEnvelopes: [] });
    for (const protocol of [1, 2, 3]) {
      await assert.rejects(conversations.send(deviceActor, conversationId, message(protocol)),
        error => error.code === "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
      await assert.rejects(attachments.initiate(deviceActor, conversationId, attachment(protocol)),
        error => error.code === "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
    }
    const groupId = crypto.randomUUID();
    await client.query("INSERT INTO conversations(id,conversation_type,title,owner_user_id) VALUES($1,'GROUP','test',$2)",
      [groupId, viewer]);
    for (const [index, userId] of [viewer, incoming].entries()) {
      await client.query(
        "INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) VALUES($1,$2,$3,1)",
        [groupId, userId, index ? "MEMBER" : "OWNER"]);
    }
    await assert.rejects(conversations.send(deviceActor, groupId, message(2)),
      error => error.code === "CONVERSATION_KEYS_NOT_READY");
    await assert.rejects(attachments.initiate(deviceActor, groupId, attachment(2)),
      error => error.code === "CONVERSATION_KEYS_NOT_READY");
    await client.query("UPDATE friendships SET friendship_status='BLOCKED' " +
      "WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)",
      [viewer, incoming]);
    await assert.rejects(conversations.send(deviceActor, conversationId, message(1)),
      error => error.code === "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
    await assert.rejects(attachments.initiate(deviceActor, conversationId, attachment(1)),
      error => error.code === "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
    await client.query("DELETE FROM friendships " +
      "WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)",
      [viewer, incoming]);
    await assert.rejects(conversations.send(deviceActor, conversationId, message(2)),
      error => error.code === "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
    await assert.rejects(attachments.initiate(deviceActor, conversationId, attachment(2)),
      error => error.code === "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
    await client.query(
      "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
      "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')",
      [crypto.randomUUID(), viewer, incoming]);
    for (const protocol of [1, 2, 3]) {
      await assert.rejects(conversations.send(deviceActor, conversationId, message(protocol)),
        error => error.code !== "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
      await assert.rejects(attachments.initiate(deviceActor, conversationId, attachment(protocol)),
        error => error.code !== "DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
    }
    const root = crypto.randomBytes(32);
    const epochId = crypto.randomUUID();
    await client.query(
      "INSERT INTO conversation_key_epochs(conversation_id,membership_version,epoch_id,created_by_device_id) VALUES($1,1,$2,$3)",
      [conversationId, epochId, deviceIds[0]]);
    for (const [index, deviceId] of deviceIds.entries()) {
      const recipient = { deviceId, agreementPublicKey: agreementKeys[index].publicKey
        .export({ type: "spki", format: "der" }).toString("base64url") };
      const wrapped = envelope(root, conversationId, epochId, deviceIds[0], 1, recipient);
      const privateKey = agreementKeys[index].privateKey.export({ type: "pkcs8", format: "pem" });
      assert.deepEqual(unwrap({ deviceId, agreementKey: privateKey }, conversationId, 1,
        { epochId, senderDeviceId: deviceIds[0], recipientEnvelope: wrapped }), root);
      await client.query(
        "INSERT INTO conversation_key_envelopes(conversation_id,membership_version,recipient_device_id,sender_device_id," +
        "ephemeral_public_key,hkdf_salt,nonce,encrypted_conversation_key) VALUES($1,1,$2,$3,$4,$5,$6,$7)",
        [conversationId, deviceId, deviceIds[0], Buffer.from(wrapped.ephemeralPublicKey, "base64url"),
          Buffer.from(wrapped.hkdfSalt, "base64url"), Buffer.from(wrapped.nonce, "base64url"),
          Buffer.from(wrapped.encryptedContentKey, "base64url")]);
    }
    const encrypted = packet(root, conversationId, deviceIds[0], 1, crypto.randomUUID(),
      "TEXT", "Tin nhắn kiểm thử", 3);
    const sent = await conversations.send(deviceActor, conversationId, encrypted);
    assert.equal(verifyMessage(root, conversationId, sent), "Tin nhắn kiểm thử");
    const upload = await attachments.initiate(deviceActor, conversationId, attachment(3));
    assert.equal(upload.status, "PENDING");
    root.fill(0);
  } finally {
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});
