"use strict";

// Real PostgreSQL queries in a private, transaction-scoped schema. ROLLBACK removes all fixtures.
const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const os = require("node:os");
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
const { ConversationService } = require("../src/conversations.ts");
const { GroupAdditionService } = require("../src/group-additions.ts");
const { ProfileService } = require("../src/profiles.ts");
const { AttachmentService } = require("../src/attachments.ts");
const { FriendshipService } = require("../src/friendships.ts");
const { PushNotificationService } = require("../src/push-notifications.ts");
const { envelope, addTargetToGroup, deviceBundle, history: seedHistory, demoText, unwrap, packet,
  verifyMessage, wireDevice, chunkAad, decrypt } = require("./seed-john-e2ee-demo.cjs");
const { isolatedDatabaseConfig, chatMigrations, applyChatMigration } = require("./chat-test-database.cjs");

function localDatabaseConfig() {
  const isolated = isolatedDatabaseConfig();
  if (isolated) return isolated;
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

function peer() {
  const agreement = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const signing = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const id = crypto.randomUUID();
  return {
    id, userId: id, deviceId: crypto.randomUUID(), agreement,
    agreementKey: agreement.privateKey.export({ type: "pkcs8", format: "pem" }),
    signingKey: signing.privateKey.export({ type: "pkcs8", format: "pem" }),
    agreementPublicKey: agreement.publicKey.export({ type: "spki", format: "der" }).toString("base64url"),
  };
}

const rejectedWith = (code) => (error) => error && error.code === code;

test("group members add friends, wrap keys, leave, and retain one group content key", async () => {
  const pool = new Pool(localDatabaseConfig());
  const client = await pool.connect();
  const schema = `chatapp_group_test_${crypto.randomBytes(8).toString("hex")}`;
  const owner = peer(), member = peer(), invited = peer(), outsider = peer(), nextFriend = peer();
  const actors = [owner, member, invited, outsider, nextFriend];
  const groupId = crypto.randomUUID();
  const root1 = crypto.randomBytes(16), root3 = crypto.randomBytes(16);
  try {
    await client.query("BEGIN");
    await client.query(`CREATE SCHEMA "${schema}"`);
    await client.query(`SET LOCAL search_path TO "${schema}"`);
    const scope = await client.query("SELECT current_schema() AS name");
    assert.equal(scope.rows[0].name, schema);
    for (const migration of chatMigrations()) await applyChatMigration(client, migration, schema + "_archive");
    for (const [index, person] of actors.entries()) {
      await client.query(
        "INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) VALUES($1,$2,$3,$4,'fixture','ACTIVE')",
        [person.userId, `group-${index}@fixture.invalid`, `fixture${index}`, `Fixture ${index}`],
      );
      const bundle = deviceBundle(person);
      await client.query(
        "INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature,fingerprint,key_version,device_status) " +
        "VALUES($1,$2,'fixture',$3,$4,$5,$6,1,'ACTIVE')",
        [person.deviceId, person.userId, bundle.agreement, bundle.signing, bundle.signature, bundle.fingerprint],
      );
    }
    for (const [a, b] of [[owner, member], [member, invited], [member, nextFriend]]) {
      await client.query(
        "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
        "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')",
        [crypto.randomUUID(), a.userId, b.userId],
      );
    }
    await client.query("INSERT INTO conversations(id,conversation_type,title,owner_user_id) VALUES($1,'GROUP','Fixture',$2)",
      [groupId, owner.userId]);
    for (const [person, role] of [[owner, "OWNER"], [member, "MEMBER"]]) {
      await client.query(
        "INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,$3)",
        [groupId, person.userId, role],
      );
    }
    const events = [];
    const realtime = {
      publishGroupMembersChanged: (id, users) => events.push({ id, users: [...users] }),
      publishMessage: () => {},
      publishAttachment: () => {},
    };
    const db = { tx: (work) => work(client), query: (...args) => client.query(...args) };
    const conversations = new ConversationService(db, realtime, { enqueueNewMessage: async () => {} });
    const additions = new GroupAdditionService(db, realtime);
    const profiles = new ProfileService(db, {}, realtime);
    const actor = (person) => ({ userId: person.userId, deviceId: person.deviceId });
    const textPacket = (root, conversationId, keyId, person, text) =>
      packet(root, conversationId, person.deviceId, crypto.randomUUID(), "TEXT", text,
        keyId, crypto.randomBytes(12));
    const sendText = async (root, conversationId, keyId, person, text) => {
      const body = textPacket(root, conversationId, keyId, person, text);
      await conversations.reserveNonces(actor(person), conversationId, {
        keyId, clientMessageId: body.clientMessageId, nonces: [body.nonce],
      });
      return conversations.send(actor(person), conversationId, body);
    };
    const groupKey = crypto.randomUUID();
    const initial = [owner, member].map((recipient) =>
      envelope(root1, groupId, groupKey, owner, recipient));
    await assert.rejects(conversations.createGroupKey(actor(member), groupId,
      { keyId: groupKey, recipientEnvelopes: initial }), rejectedWith("GROUP_OWNER_REQUIRED"));
    await conversations.createGroupKey(actor(owner), groupId,
      { keyId: groupKey, recipientEnvelopes: initial });
    const oldMessage = await sendText(root1, groupId, groupKey, member, "Hello group");

    await assert.rejects(additions.prepare(actor(outsider), groupId,
      { operationId: crypto.randomUUID(), memberUserIds: [invited.userId] }), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(additions.prepare(actor(member), groupId,
      { operationId: crypto.randomUUID(), memberUserIds: [outsider.userId] }), rejectedWith("CONVERSATION_MEMBER_NOT_A_FRIEND"));
    const operationId = crypto.randomUUID();
    const prepared = await additions.prepare(actor(member), groupId, { operationId, memberUserIds: [invited.userId] });
    assert.deepEqual(prepared.devices.map((device) => device.deviceId), [invited.deviceId]);
    assert.equal(prepared.keyId, groupKey);
    const ownerEnvelope = await conversations.keyContext(actor(owner), groupId, groupKey);
    const memberEnvelope = await conversations.keyContext(actor(member), groupId, groupKey);
    const invitation = { keyId: groupKey, recipientEnvelopes: [envelope(root1, groupId, groupKey, member, invited)] };
    await assert.rejects(additions.commit(actor(owner), groupId, operationId, invitation), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(additions.commit(actor(member), groupId, operationId,
      { keyId: groupKey, recipientEnvelopes: [...invitation.recipientEnvelopes, initial[0]] }),
    rejectedWith("RECIPIENT_ENVELOPES_MISMATCH"));
    await additions.commit(actor(member), groupId, operationId, invitation);
    await additions.commit(actor(member), groupId, operationId, invitation);
    const received = await conversations.keyContext(actor(invited), groupId, groupKey);
    assert.equal(received.senderDevice.deviceId, member.deviceId);
    assert.deepEqual(unwrap(invited, groupId, received), root1);
    assert.deepEqual(await conversations.keyContext(actor(owner), groupId, groupKey), ownerEnvelope);
    assert.deepEqual(await conversations.keyContext(actor(member), groupId, groupKey), memberEnvelope);
    assert.equal(verifyMessage(root1, groupId, oldMessage), "Hello group");
    assert.equal((await conversations.latestMessages(actor(invited), groupId, 20))[0].id, oldMessage.id);

    const unsent = textPacket(root1, groupId, groupKey, invited, "Prepared before leaving");
    await conversations.reserveNonces(actor(invited), groupId, {
      keyId: groupKey, clientMessageId: unsent.clientMessageId, nonces: [unsent.nonce],
    });
    await assert.rejects(conversations.leaveGroup(actor(owner), groupId), rejectedWith("GROUP_OWNER_CANNOT_LEAVE"));
    await conversations.leaveGroup(actor(invited), groupId);
    await conversations.leaveGroup(actor(invited), groupId);
    const state = await client.query("SELECT active_key_id FROM conversations WHERE id=$1", [groupId]);
    assert.equal(state.rows[0].active_key_id, groupKey);
    assert.ok(events.some((event) => event.id === groupId && event.users.includes(invited.userId)));
    assert.equal((await conversations.list(actor(invited))).length, 0);
    assert.equal((await conversations.list(actor(member)))[0].keySetupRequired, false);
    await assert.rejects(conversations.keyContext(actor(invited), groupId, groupKey), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(conversations.latestMessages(actor(invited), groupId, 20), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(conversations.send(actor(invited), groupId, unsent), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    assert.deepEqual(await conversations.keyContext(actor(member), groupId, groupKey), memberEnvelope);
    const nextMessage = await sendText(root1, groupId, groupKey, member, "Same group key");
    assert.equal(verifyMessage(root1, groupId, nextMessage), "Same group key");
    await assert.rejects(conversations.createGroupKey(actor(owner), groupId,
      { keyId: crypto.randomUUID(), recipientEnvelopes: initial }), rejectedWith("CONVERSATION_KEY_ALREADY_SET"));

    const rejoin = crypto.randomUUID();
    await additions.prepare(actor(member), groupId, { operationId: rejoin, memberUserIds: [invited.userId] });
    await additions.commit(actor(member), groupId, rejoin,
      { keyId: groupKey, recipientEnvelopes: [envelope(root1, groupId, groupKey, member, invited)] });
    assert.deepEqual(unwrap(invited, groupId, await conversations.keyContext(actor(invited), groupId, groupKey)), root1);
    await assert.rejects(conversations.send(actor(invited), groupId, unsent), rejectedWith("CHAT_NONCE_NOT_RESERVED"));

    const unfinished = crypto.randomUUID();
    await additions.prepare(actor(member), groupId, { operationId: unfinished, memberUserIds: [nextFriend.userId] });
    await conversations.leaveGroup(actor(member), groupId);
    await assert.rejects(additions.commit(actor(member), groupId, unfinished,
      { keyId: groupKey, recipientEnvelopes: [envelope(root1, groupId, groupKey, member, nextFriend)] }),
    rejectedWith("CONVERSATION_ACCESS_DENIED"));
    assert.equal((await client.query("SELECT 1 FROM group_member_additions WHERE id=$1", [unfinished])).rowCount, 0);
    assert.deepEqual(unwrap(invited, groupId, await conversations.keyContext(actor(invited), groupId, groupKey)), root1);
    assert.equal((await client.query("SELECT 1 FROM conversation_keys WHERE conversation_id=$1", [groupId])).rowCount, 1);

    await client.query("UPDATE conversation_keys SET nonce_count=1048575 WHERE key_id=$1", [groupKey]);
    await assert.rejects(conversations.reserveNonces(actor(owner), groupId, {
      keyId: groupKey, clientMessageId: crypto.randomUUID(), attachmentId: crypto.randomUUID(),
      nonces: Array.from({ length: 26 }, () => crypto.randomBytes(12).toString("base64url")),
    }), rejectedWith("GROUP_NONCE_LIMIT_REACHED"));
    await sendText(root1, groupId, groupKey, owner, "Last nonce");
    await assert.rejects(sendText(root1, groupId, groupKey, owner, "Full"), rejectedWith("GROUP_NONCE_LIMIT_REACHED"));
    assert.equal((await conversations.writableKeyState(actor(owner), groupId)).keyId, groupKey);
    assert.equal((await conversations.latestMessages(actor(invited), groupId, 20)).length, 3);

    const secondGroup = crypto.randomUUID(), secondKey = crypto.randomUUID();
    await client.query("INSERT INTO conversations(id,conversation_type,title,owner_user_id) VALUES($1,'GROUP','Fixture 2',$2)",
      [secondGroup, owner.userId]);
    for (const [person, role] of [[owner, "OWNER"], [member, "MEMBER"]]) {
      await client.query(
        "INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,$3)",
        [secondGroup, person.userId, role],
      );
    }
    await conversations.createGroupKey(actor(owner), secondGroup, { keyId: secondKey,
      recipientEnvelopes: [owner, member].map((recipient) =>
        envelope(root3, secondGroup, secondKey, owner, recipient)) });
    const multiOperation = crypto.randomUUID();
    const multiPlan = await additions.prepare(actor(member), secondGroup,
      { operationId: multiOperation, memberUserIds: [invited.userId, nextFriend.userId] });
    assert.deepEqual(new Set(multiPlan.devices.map((device) => device.deviceId)),
      new Set([invited.deviceId, nextFriend.deviceId]));
    const recipientEnvelopes = [invited, nextFriend].map(recipient => envelope(root3, secondGroup, secondKey, member, recipient));
    await assert.rejects(additions.commit(actor(member), secondGroup, multiOperation,
      { keyId: secondKey, recipientEnvelopes: recipientEnvelopes.slice(0, 1) }), rejectedWith("RECIPIENT_ENVELOPES_MISMATCH"));
    await additions.commit(actor(member), secondGroup, multiOperation, { keyId: secondKey, recipientEnvelopes });
    for (const recipient of [invited, nextFriend]) {
      const key = await conversations.keyContext(actor(recipient), secondGroup, secondKey);
      assert.equal(key.senderDevice.deviceId, member.deviceId);
      assert.deepEqual(unwrap(recipient, secondGroup, key), root3);
    }

    // Profiles are visible to group peers even without a friendship, but not to outsiders or blocked peers.
    const groupProfile = await profiles.groupMemberProfile(actor(owner), secondGroup, invited.userId);
    assert.equal(groupProfile.id, invited.userId);
    assert.equal(groupProfile.friendshipStatus, "NONE");
    const avatarBytes = Buffer.from("fixture-avatar");
    await client.query("INSERT INTO profile_avatars(user_id,content_type,image_bytes,byte_size,sha256) " +
      "VALUES($1,'image/jpeg',$2,$3,$4)",
    [invited.userId, avatarBytes, avatarBytes.length, crypto.createHash("sha256").update(avatarBytes).digest()]);
    assert.deepEqual((await profiles.peerAvatar(actor(owner), invited.userId)).imageBytes, avatarBytes);
    await assert.rejects(profiles.peerAvatar(actor(outsider), invited.userId), rejectedWith("PROFILE_AVATAR_NOT_FOUND"));
    await assert.rejects(profiles.groupMemberProfile(actor(outsider), secondGroup, invited.userId), rejectedWith("USER_NOT_FOUND"));
    await assert.rejects(profiles.groupMemberProfile(actor(owner), secondGroup, outsider.userId), rejectedWith("USER_NOT_FOUND"));
    await client.query(
      "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
      "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'BLOCKED')",
      [crypto.randomUUID(), owner.userId, invited.userId],
    );
    await assert.rejects(profiles.groupMemberProfile(actor(owner), secondGroup, invited.userId), rejectedWith("USER_NOT_FOUND"));
    await assert.rejects(profiles.peerAvatar(actor(owner), invited.userId), rejectedWith("PROFILE_AVATAR_NOT_FOUND"));
    await client.query("DELETE FROM friendships WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)",
      [owner.userId, invited.userId]);
    await client.query(
      "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
      "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'PENDING')",
      [crypto.randomUUID(), owner.userId, invited.userId],
    );
    assert.equal((await profiles.groupMemberProfile(actor(owner), secondGroup, invited.userId)).friendshipStatus, "PENDING_OUTGOING");
    assert.equal((await profiles.groupMemberProfile(actor(invited), secondGroup, owner.userId)).friendshipStatus, "PENDING_INCOMING");
    await client.query("DELETE FROM friendships WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)",
      [owner.userId, invited.userId]);

    const historyMessage = await sendText(root3, secondGroup, secondKey, member, "History remains");
    await conversations.leaveGroup(actor(invited), secondGroup);
    await assert.rejects(conversations.close(actor(member), secondGroup), rejectedWith("GROUP_OWNER_REQUIRED"));
    const eventCount = events.length;
    await conversations.close(actor(owner), secondGroup);
    await conversations.close(actor(owner), secondGroup);
    assert.equal(events.length, eventCount + 1);
    assert.deepEqual(new Set(events.at(-1).users), new Set([owner.userId, member.userId, nextFriend.userId]));
    const closed = (await conversations.list(actor(member))).find((item) => item.id === secondGroup);
    assert.equal(closed.status, "CLOSED");
    assert.equal(closed.keyId, secondKey);
    const historyAfterClose = await conversations.latestMessages(actor(member), secondGroup, 20);
    assert.equal(historyAfterClose.length, 1);
    assert.equal(verifyMessage(root3, secondGroup, historyAfterClose[0]), "History remains");
    assert.equal(historyAfterClose[0].id, historyMessage.id);
    assert.deepEqual(unwrap(member, secondGroup,
      await conversations.keyContext(actor(member), secondGroup, secondKey)), root3);
    assert.equal((await profiles.groupMemberProfile(actor(member), secondGroup, invited.userId)).id, invited.userId);
    assert.deepEqual((await profiles.peerAvatar(actor(owner), invited.userId)).imageBytes, avatarBytes);
    await assert.rejects(profiles.groupMemberProfile(actor(invited), secondGroup, member.userId), rejectedWith("USER_NOT_FOUND"));
    await assert.rejects(conversations.latestMessages(actor(outsider), secondGroup, 20), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(conversations.send(actor(member), secondGroup,
      textPacket(root3, secondGroup, secondKey, member, "Must not send")),
    rejectedWith("CONVERSATION_CLOSED"));
    await assert.rejects(additions.prepare(actor(member), secondGroup,
      { operationId: crypto.randomUUID(), memberUserIds: [invited.userId] }), rejectedWith("GROUP_UNAVAILABLE"));

    // Exercise the seed script's complete prepare/commit sequence against the real service.
    const seedGroup = crypto.randomUUID(), seedKey = crypto.randomUUID(), seedRoot = crypto.randomBytes(16);
    const tempBase = path.resolve(os.tmpdir());
    const uploadRoot = fs.mkdtempSync(path.join(tempBase, "chatapp-seed-upload-test-"));
    assert.equal(path.dirname(uploadRoot), tempBase);
    const previousStorage = process.env.CHATAPP_STORAGE_ROOT;
    process.env.CHATAPP_STORAGE_ROOT = uploadRoot;
    const attachments = new AttachmentService(db, realtime);
    try {
      await client.query("INSERT INTO conversations(id,conversation_type,title,owner_user_id) VALUES($1,'GROUP','Seed fixture',$2)", [seedGroup, owner.userId]);
      for (const [person, role] of [[owner, "OWNER"], [member, "MEMBER"]]) {
        await client.query("INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,$3)", [seedGroup, person.userId, role]);
      }
      await conversations.createGroupKey(actor(owner), seedGroup, { keyId: seedKey,
        recipientEnvelopes: [owner, member].map(recipient => envelope(seedRoot, seedGroup, seedKey, owner, recipient)) });
      const request = async (method, uri, _token, body) => {
        const path = new URL(uri, "http://localhost");
        if (method === "GET" && path.pathname.endsWith("/messages")) return conversations.latestMessages(actor(member), seedGroup, 100);
        if (method === "POST" && path.pathname.endsWith("/nonces")) return conversations.reserveNonces(actor(member), seedGroup, body);
        if (method === "POST" && path.pathname.endsWith("/attachments")) return attachments.initiate(actor(member), seedGroup, body);
        if (method === "PUT" && path.pathname.includes("/chunks/")) {
          const attachmentId = path.pathname.split("/")[2];
          return attachments.uploadChunk(actor(member), attachmentId, 0, crypto.createHash("sha256").update(body).digest("base64url"), body);
        }
        if (method === "POST" && path.pathname.endsWith("/finalize")) return attachments.finalizeUpload(actor(member), path.pathname.split("/")[2]);
        if (method === "POST" && path.pathname.endsWith("/messages")) return conversations.send(actor(member), seedGroup, body);
        if (method === "POST" && path.pathname.endsWith("/member-additions")) return additions.prepare(actor(member), seedGroup, body);
        const operation = path.pathname.match(/member-additions\/([^/]+)/)?.[1];
        if (method === "POST" && path.pathname.endsWith("/commit")) return additions.commit(actor(member), seedGroup, operation, body);
        throw Error("Unexpected seed request.");
      };
      const sender = { ...member, id: member.userId, index: 1, secretSeed: crypto.randomBytes(16).toString("base64url") };
      const fixture = { id: seedGroup, keyId: seedKey, type: "GROUP", root: seedRoot, peers: [sender], peerRoots: new Map([[sender.id, seedRoot]]), targetPresent: false };
      await seedHistory([fixture], { run: "test" }, { id: invited.userId }, new Map([[sender.id, "fixture-token"]]), 2, request);
      await addTargetToGroup(fixture, { run: "test" }, { id: invited.userId }, "test-token", request);
      const addedKey = await conversations.keyContext(actor(invited), seedGroup, seedKey);
      const receivedRoot = unwrap(invited, seedGroup, addedKey);
      assert.deepEqual(receivedRoot, seedRoot);
      const oldMessages = await conversations.latestMessages(actor(invited), seedGroup, 20);
      assert.equal(oldMessages.length, 2);
      assert.equal(verifyMessage(receivedRoot, seedGroup, oldMessages[0]), demoText(0, sender.index, seedGroup));
      const file = JSON.parse(verifyMessage(receivedRoot, seedGroup, oldMessages[1])).files[0];
      const sampleAttachmentId = file.attachmentId;
      const wire = await attachments.downloadChunk(actor(invited), sampleAttachmentId, 0);
      const aad = chunkAad(seedGroup, seedKey, member.deviceId, sampleAttachmentId, 0);
      const decrypted = decrypt(receivedRoot, wire.subarray(0, 12), aad, wire.subarray(12));
      assert.deepEqual(decrypted, fs.readFileSync(path.join(__dirname, "demo-avatars", "avatar-01.jpg")));
      receivedRoot.fill(0);
    } finally {
      seedRoot.fill(0);
      if (previousStorage === undefined) delete process.env.CHATAPP_STORAGE_ROOT; else process.env.CHATAPP_STORAGE_ROOT = previousStorage;
      fs.rmSync(uploadRoot, { recursive: true, force: true });
    }
  } finally {
    root1.fill(0);
    root3.fill(0);
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});

test("personal settings preserve shared history, suppress only the selected recipient, and allow unfriending", async () => {
  const pool = new Pool(localDatabaseConfig());
  const client = await pool.connect();
  const schema = "chatapp_settings_test_" + crypto.randomBytes(8).toString("hex");
  const owner = peer(), sender = peer(), guest = peer(), outsider = peer();
  const actors = [owner, sender, guest, outsider];
  const fixture = [];
  try {
    await client.query("BEGIN");
    await client.query(`CREATE SCHEMA "${schema}"`);
    await client.query(`SET LOCAL search_path TO "${schema}"`);
    const migrations = chatMigrations();
    const settingsIndex = migrations.findIndex((file) => file.startsWith("V32__"));
    assert.ok(settingsIndex > 0);
    for (const migration of migrations.slice(0, settingsIndex)) {
      await applyChatMigration(client, migration, schema + "_archive");
    }
    for (const [index, person] of actors.entries()) {
      await client.query(
        "INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) " +
        "VALUES($1,$2,$3,$3,'fixture','ACTIVE')", [person.userId, `settings${index}@fixture.invalid`, `settings${index}`],
      );
      const bundle = deviceBundle(person);
      await client.query(
        "INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature,fingerprint,key_version,device_status) " +
        "VALUES($1,$2,'fixture',$3,$4,$5,$6,1,'ACTIVE')",
        [person.deviceId, person.userId, bundle.agreement, bundle.signing, bundle.signature, bundle.fingerprint],
      );
      await client.query(
        "INSERT INTO device_push_tokens(device_id,user_id,registration_token) VALUES($1,$2,$3)",
        [person.deviceId, person.userId, `settings-token-${index}`],
      );
      await client.query(
        "INSERT INTO auth_sessions(id,user_id,device_id,access_token_hash,refresh_token_hash,access_expires_at,refresh_expires_at) " +
        "VALUES($1,$2,$3,$4,$5,now()+interval '1 hour',now()+interval '1 hour')",
        [crypto.randomUUID(), person.userId, person.deviceId, crypto.randomBytes(32), crypto.randomBytes(32)],
      );
    }
    await client.query(
      "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
      "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')",
      [crypto.randomUUID(), owner.userId, sender.userId],
    );

    const addMessage = async (chat, sequenceNumber) => {
      const messageId = crypto.randomUUID();
      const clientMessageId = crypto.randomUUID();
      const nonce = crypto.randomBytes(12);
      await client.query(
        "INSERT INTO chat_nonces(key_id,nonce,reservation_id,device_id,client_message_id,ordinal,expires_at) " +
        "VALUES($1,$2,$3,$4,$5,0,now()+interval '1 day')",
        [chat.keyId, nonce, crypto.randomUUID(), sender.deviceId, clientMessageId],
      );
      await client.query(
        "INSERT INTO encrypted_messages(id,conversation_id,sender_device_id,client_message_id,sequence_number," +
        "packet_kind,nonce,ciphertext,key_id) VALUES($1,$2,$3,$4,$5,'TEXT',$6,$7,$8)",
        [messageId, chat.id, sender.deviceId, clientMessageId, sequenceNumber, nonce, Buffer.alloc(32), chat.keyId],
      );
      await client.query("UPDATE conversations SET next_sequence=$2 WHERE id=$1", [chat.id, sequenceNumber + 1]);
      return { messageId, sequenceNumber, conversationId: chat.id, conversationType: chat.type, packetKind: "TEXT",
        senderName: "Fixture", senderUserId: sender.userId, recipientUserIds: chat.recipients };
    };

    for (const type of ["DIRECT", "GROUP"]) {
      const id = crypto.randomUUID(), keyId = crypto.randomUUID();
      const direct = type === "DIRECT";
      await client.query(
        "INSERT INTO conversations(id,conversation_type,title,owner_user_id,direct_user_low_id,direct_user_high_id) " +
        "VALUES($1,$2,'Fixture',$3,LEAST($4::uuid,$5::uuid),GREATEST($4::uuid,$5::uuid))",
        [id, type, owner.userId, direct ? owner.userId : null, direct ? sender.userId : null],
      );
      for (const person of direct ? [owner, sender] : [owner, sender, guest]) {
        await client.query(
          "INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,$3)",
          [id, person.userId, person === owner ? "OWNER" : "MEMBER"],
        );
      }
      await client.query(
        "INSERT INTO conversation_keys(conversation_id,key_id,created_by_device_id,conversation_type,direct_salt,direct_accounts) " +
        "VALUES($1,$2,$3,$4,$5,$6)",
        [id, keyId, owner.deviceId, type, direct ? crypto.randomBytes(32) : null, direct ? "[]" : null],
      );
      await client.query("UPDATE conversations SET active_key_id=$2 WHERE id=$1", [id, keyId]);
      const chat = { id, keyId, type, recipients: direct ? [owner.userId] : [owner.userId, guest.userId] };
      fixture.push({ chat, before: await addMessage(chat, 1) });
    }
    for (const migration of migrations.slice(settingsIndex)) {
      await applyChatMigration(client, migration, schema + "_archive");
    }

    const db = { query: (...args) => client.query(...args), tx: (work) => work(client) };
    const settingsEvents = [], friendshipEvents = [];
    const realtime = {
      publishConversationSettingsChanged: (...event) => settingsEvents.push(event),
      publishFriendshipChanged: (users) => friendshipEvents.push(users),
    };
    const push = new PushNotificationService(db);
    const chats = new ConversationService(db, realtime, push);
    const friends = new FriendshipService(db, realtime);
    const listed = async (actor, id) => (await chats.list(actor, true)).find((row) => row.id === id);
    const deliveries = async (messageId) => new Map((await client.query(
      "SELECT user_id,delivery_status FROM push_notification_outbox WHERE message_id=$1", [messageId],
    )).rows.map((row) => [row.user_id, row.delivery_status]));

    for (const { chat, before } of fixture) {
      const baseline = await listed(owner, chat.id);
      assert.deepEqual(baseline.settings, { notificationsMuted: false, clearedThroughSequence: null, version: 0 });
      assert.equal(baseline.latestMessage.id, before.messageId);
      await assert.rejects(chats.updateSettings(outsider, chat.id, { notificationsMuted: true }),
        rejectedWith("CONVERSATION_ACCESS_DENIED"));
      await push.enqueueNewMessage(client, before);
      const muted = await chats.updateSettings(owner, chat.id, { notificationsMuted: true });
      assert.equal(muted.notificationsMuted, true);
      assert.equal((await deliveries(before.messageId)).get(owner.userId), "DEVICE_PROCESSED");
      assert.equal((await listed(sender, chat.id)).settings.notificationsMuted, false);
      assert.equal((await listed(owner, chat.id)).latestMessage.id, before.messageId);

      const during = await addMessage(chat, 2);
      await push.enqueueNewMessage(client, during);
      assert.equal((await deliveries(during.messageId)).has(owner.userId), false);
      if (chat.type === "GROUP") {
        assert.equal((await deliveries(during.messageId)).get(guest.userId), "PENDING");
      }
      await chats.updateSettings(owner, chat.id, { notificationsMuted: false });
      const pending = await addMessage(chat, 3);
      await push.enqueueNewMessage(client, pending);
      assert.equal((await deliveries(pending.messageId)).get(owner.userId), "PENDING");
      const cleared = await chats.updateSettings(owner, chat.id, { clearThroughSequence: 3 });
      assert.equal(cleared.clearedThroughSequence, 3);
      assert.equal((await deliveries(pending.messageId)).get(owner.userId), "DEVICE_PROCESSED");
      if (chat.type === "GROUP") {
        assert.equal((await deliveries(pending.messageId)).get(guest.userId), "PENDING");
      }
      assert.equal((await listed(owner, chat.id)).latestMessage, null);
      assert.deepEqual(await chats.messagesAfter(owner, chat.id, 0, true), []);
      assert.deepEqual(await chats.latestMessages(owner, chat.id, 20), []);
      assert.deepEqual(await chats.messagesBefore(owner, chat.id, 4, 20, true), []);
      assert.deepEqual((await chats.latestMessages(sender, chat.id, 20)).map((message) => message.sequenceNumber), [1, 2, 3]);
      assert.deepEqual(settingsEvents.at(-1), [chat.id, owner.userId]);

      const after = await addMessage(chat, 4);
      await push.enqueueNewMessage(client, after);
      assert.equal((await deliveries(after.messageId)).get(owner.userId), "PENDING");
      await chats.updateSettings(owner, chat.id, { clearThroughSequence: 3 });
      assert.equal((await listed(owner, chat.id)).latestMessage.id, after.messageId);
      assert.deepEqual((await chats.messagesAfter(owner, chat.id, 0)).map((message) => message.sequenceNumber), [4]);
      assert.deepEqual((await chats.latestMessages(sender, chat.id, 20)).map((message) => message.sequenceNumber), [1, 2, 3, 4]);
      assert.equal((await listed(owner, chat.id)).members.length, baseline.members.length);
    }

    await friends.remove(outsider, sender.userId);
    assert.equal((await friends.listAccepted(owner)).length, 1);
    await friends.remove(owner, sender.userId);
    await friends.remove(owner, sender.userId);
    assert.deepEqual(await friends.listAccepted(owner), []);
    assert.deepEqual(await friends.listAccepted(sender), []);
    assert.deepEqual(friendshipEvents, [[owner.userId, sender.userId]]);
    assert.equal((await chats.latestMessages(sender, fixture[0].chat.id, 20)).length, 4);
    await friends.request(owner, sender.userId);
    await friends.remove(owner, sender.userId);
    assert.equal((await friends.listIncoming(sender))[0].userId, owner.userId);
  } finally {
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});
