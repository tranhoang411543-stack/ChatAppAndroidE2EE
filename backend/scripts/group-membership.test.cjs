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
const { envelope, additionEnvelope, addTargetToGroup, deviceBundle, history: seedHistory, demoText, stableUuid, unwrap, packet, verifyMessage } = require("./seed-john-e2ee-demo.cjs");

function localDatabaseConfig() {
  if (process.env.CHATAPP_SEED_TEST_DATABASE_URL) {
    const url = new URL(process.env.CHATAPP_SEED_TEST_DATABASE_URL);
    if (!["127.0.0.1", "localhost", "[::1]"].includes(url.hostname)
        || Number(url.port || 5432) === 5434 || !/^\/chatapp_seed_test_[0-9a-f]{16}$/.test(url.pathname)) {
      throw Error("The isolated test database URL is not permitted.");
    }
    return { connectionString: url.toString(), connectionTimeoutMillis: 5000 };
  }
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
  return {
    userId: crypto.randomUUID(), deviceId: crypto.randomUUID(), agreement,
    agreementKey: agreement.privateKey.export({ type: "pkcs8", format: "pem" }),
    signingKey: signing.privateKey.export({ type: "pkcs8", format: "pem" }),
    agreementPublicKey: agreement.publicKey.export({ type: "spki", format: "der" }).toString("base64url"),
  };
}

// Mirrors MessageCrypto.wrapGroupKeyForNewMembers: sender's private key plus recipient's public key.
function memberEnvelope(root, groupId, epochId, sender, version, recipient) {
  const shared = crypto.diffieHellman({ privateKey: sender.agreement.privateKey, publicKey: recipient.agreement.publicKey });
  const salt = crypto.randomBytes(32), nonce = crypto.randomBytes(12);
  const context = `${groupId}|${epochId}|${sender.deviceId}|${version}|${recipient.deviceId}`;
  const wrappingKey = Buffer.from(crypto.hkdfSync("sha256", shared, salt,
    Buffer.from(`chatapp-v1|conversation-key|${context}`), 16));
  try {
    const cipher = crypto.createCipheriv("aes-128-gcm", wrappingKey, nonce);
    cipher.setAAD(Buffer.from(`chatapp-v1|conversation-envelope|${context}`));
    const ciphertext = Buffer.concat([cipher.update(root), cipher.final(), cipher.getAuthTag()]);
    return {
      recipientDeviceId: recipient.deviceId, ephemeralPublicKey: sender.agreementPublicKey,
      hkdfSalt: salt.toString("base64url"), nonce: nonce.toString("base64url"),
      encryptedContentKey: ciphertext.toString("base64url"),
    };
  } finally {
    shared.fill(0);
    wrappingKey.fill(0);
  }
}

const rejectedWith = (code) => (error) => error && error.code === code;

test("group members add friends, wrap keys, leave, and rotate the group key", async () => {
  const pool = new Pool(localDatabaseConfig());
  const client = await pool.connect();
  const schema = `chatapp_group_test_${crypto.randomBytes(8).toString("hex")}`;
  const owner = peer(), member = peer(), invited = peer(), outsider = peer(), nextFriend = peer();
  const actors = [owner, member, invited, outsider, nextFriend];
  const groupId = crypto.randomUUID();
  const root1 = crypto.randomBytes(32), root2 = crypto.randomBytes(32), root3 = crypto.randomBytes(32);
  try {
    await client.query("BEGIN");
    await client.query(`CREATE SCHEMA "${schema}"`);
    await client.query(`SET LOCAL search_path TO "${schema}"`);
    const scope = await client.query("SELECT current_schema() AS name");
    assert.equal(scope.rows[0].name, schema);
    for (const migration of [
      "V1__initial_schema.sql", "V2__verified_email_and_phone_login.sql", "V4__profile_metadata_avatar_and_multi_device.sql",
      "V7__conversation_key_epochs_and_device_approval.sql", "V17__group_avatar_catalog.sql",
      "V21__group_member_addition_staging.sql",
    ]) {
      await client.query(fs.readFileSync(path.join(__dirname, "../src/main/resources/db/migration", migration), "utf8"));
    }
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
        "INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) VALUES($1,$2,$3,1)",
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
    const epoch1 = crypto.randomUUID();
    const initial = [owner, member].map((recipient) =>
      envelope(root1, groupId, epoch1, owner.deviceId, 1, recipient));
    await assert.rejects(conversations.createKeyEpoch(actor(member), groupId,
      { membershipVersion: 1, epochId: epoch1, recipientEnvelopes: initial }), rejectedWith("GROUP_OWNER_REQUIRED"));
    await conversations.createKeyEpoch(actor(owner), groupId,
      { membershipVersion: 1, epochId: epoch1, recipientEnvelopes: initial });
    const oldMessage = await conversations.send(actor(member), groupId,
      packet(root1, groupId, member.deviceId, 1, crypto.randomUUID(), "TEXT", "Hello group", 2));

    await assert.rejects(additions.prepare(actor(outsider), groupId,
      { operationId: crypto.randomUUID(), memberUserIds: [invited.userId] }), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(additions.prepare(actor(member), groupId,
      { operationId: crypto.randomUUID(), memberUserIds: [outsider.userId] }), rejectedWith("CONVERSATION_MEMBER_NOT_A_FRIEND"));
    const operationId = crypto.randomUUID();
    const prepared = await additions.prepare(actor(member), groupId, { operationId, memberUserIds: [invited.userId] });
    assert.deepEqual(prepared.devices.map((device) => device.deviceId), [invited.deviceId]);
    await assert.rejects(additions.history(actor(owner), groupId, operationId, "EPOCH"), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(additions.commit(actor(member), groupId, operationId), rejectedWith("GROUP_HISTORY_KEYS_INCOMPLETE"));
    await additions.stage(actor(member), groupId, operationId, { envelopes: [{ kind: "EPOCH", itemId: epoch1,
      ...additionEnvelope(root1, groupId, epoch1, member, 1, invited) }] });
    await additions.commit(actor(member), groupId, operationId);
    await additions.commit(actor(member), groupId, operationId);
    const received = await conversations.keyEnvelope(actor(invited), groupId, 1);
    assert.equal(received.envelopeScheme, 2);
    assert.equal(received.senderDeviceId, member.deviceId);
    assert.deepEqual(unwrap(invited, groupId, 1, received), root1);
    assert.equal(verifyMessage(root1, groupId, oldMessage), "Hello group");

    await assert.rejects(conversations.leaveGroup(actor(owner), groupId), rejectedWith("GROUP_OWNER_CANNOT_LEAVE"));
    await conversations.leaveGroup(actor(invited), groupId);
    await conversations.leaveGroup(actor(invited), groupId);
    const state = await client.query("SELECT membership_version FROM conversations WHERE id=$1", [groupId]);
    assert.equal(Number(state.rows[0].membership_version), 2);
    assert.ok(events.some((event) => event.id === groupId && event.users.includes(invited.userId)));
    assert.equal((await conversations.list(actor(invited))).length, 0);
    const visibleDuringRotation = await conversations.list(actor(member));
    assert.equal(visibleDuringRotation.length, 1);
    assert.equal(visibleDuringRotation[0].keySetupRequired, true);
    await assert.rejects(conversations.keyEnvelope(actor(invited), groupId, 1), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(conversations.send(actor(member), groupId,
      packet(root1, groupId, member.deviceId, 1, crypto.randomUUID(), "TEXT", "old key", 2)),
    rejectedWith("MEMBERSHIP_VERSION_STALE"));

    const epoch2 = crypto.randomUUID();
    const rotated = [owner, member].map((recipient) =>
      envelope(root2, groupId, epoch2, member.deviceId, 2, recipient));
    await assert.rejects(conversations.createKeyEpoch(actor(invited), groupId,
      { membershipVersion: 2, epochId: epoch2, recipientEnvelopes: rotated }), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await conversations.createKeyEpoch(actor(member), groupId,
      { membershipVersion: 2, epochId: epoch2, recipientEnvelopes: rotated });
    assert.deepEqual(new Set(events.at(-1).users), new Set([owner.userId, member.userId]));
    for (const remaining of [owner, member]) {
      const key = await conversations.keyEnvelope(actor(remaining), groupId, 2);
      assert.deepEqual(unwrap(remaining, groupId, 2, key), root2);
    }
    const newMessage = await conversations.send(actor(member), groupId,
      packet(root2, groupId, member.deviceId, 2, crypto.randomUUID(), "TEXT", "New group key", 2));
    assert.equal(verifyMessage(root2, groupId, newMessage), "New group key");
    assert.throws(() => verifyMessage(root1, groupId, newMessage));

    const rejoinOperation = crypto.randomUUID();
    await additions.prepare(actor(member), groupId, { operationId: rejoinOperation, memberUserIds: [invited.userId] });
    const history = await additions.history(actor(member), groupId, rejoinOperation, "EPOCH");
    assert.equal(history.length, 2);
    await additions.stage(actor(member), groupId, rejoinOperation, { envelopes: history.map((epoch) => ({
      kind: "EPOCH", itemId: epoch.id,
      ...memberEnvelope(epoch.membershipVersion === 1 ? root1 : root2,
        groupId, epoch.id, member, epoch.membershipVersion, invited),
    })) });
    await additions.commit(actor(member), groupId, rejoinOperation);
    for (const [version, root] of [[1, root1], [2, root2]]) {
      assert.deepEqual(unwrap(invited, groupId, version,
        await conversations.keyEnvelope(actor(invited), groupId, version)), root);
    }

    const unfinished = crypto.randomUUID();
    await additions.prepare(actor(member), groupId, { operationId: unfinished, memberUserIds: [nextFriend.userId] });
    await conversations.leaveGroup(actor(invited), groupId);
    await assert.rejects(additions.commit(actor(member), groupId, unfinished), rejectedWith("MEMBERSHIP_VERSION_STALE"));
    await conversations.leaveGroup(actor(member), groupId);
    await assert.rejects(additions.history(actor(member), groupId, unfinished, "EPOCH"), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(additions.stage(actor(member), groupId, unfinished, { envelopes: [{
      kind: "EPOCH", itemId: epoch2, ...memberEnvelope(root2, groupId, epoch2, member, 2, nextFriend),
    }] }), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(additions.commit(actor(member), groupId, unfinished), rejectedWith("CONVERSATION_ACCESS_DENIED"));

    const secondGroup = crypto.randomUUID(), secondEpoch = crypto.randomUUID();
    await client.query("INSERT INTO conversations(id,conversation_type,title,owner_user_id) VALUES($1,'GROUP','Fixture 2',$2)",
      [secondGroup, owner.userId]);
    for (const [person, role] of [[owner, "OWNER"], [member, "MEMBER"]]) {
      await client.query(
        "INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) VALUES($1,$2,$3,1)",
        [secondGroup, person.userId, role],
      );
    }
    await conversations.createKeyEpoch(actor(owner), secondGroup, { membershipVersion: 1, epochId: secondEpoch,
      recipientEnvelopes: [owner, member].map((recipient) =>
        envelope(root3, secondGroup, secondEpoch, owner.deviceId, 1, recipient)) });
    const multiOperation = crypto.randomUUID();
    const multiPlan = await additions.prepare(actor(member), secondGroup,
      { operationId: multiOperation, memberUserIds: [invited.userId, nextFriend.userId] });
    assert.deepEqual(new Set(multiPlan.devices.map((device) => device.deviceId)),
      new Set([invited.deviceId, nextFriend.deviceId]));
    const stagedFor = (recipient) => ({ kind: "EPOCH", itemId: secondEpoch,
      ...memberEnvelope(root3, secondGroup, secondEpoch, member, 1, recipient) });
    await additions.stage(actor(member), secondGroup, multiOperation, { envelopes: [stagedFor(invited)] });
    await assert.rejects(additions.commit(actor(member), secondGroup, multiOperation), rejectedWith("GROUP_HISTORY_KEYS_INCOMPLETE"));
    await additions.stage(actor(member), secondGroup, multiOperation, { envelopes: [stagedFor(nextFriend)] });
    await additions.commit(actor(member), secondGroup, multiOperation);
    for (const recipient of [invited, nextFriend]) {
      const key = await conversations.keyEnvelope(actor(recipient), secondGroup, 1);
      assert.equal(key.senderDeviceId, member.deviceId);
      assert.deepEqual(unwrap(recipient, secondGroup, 1, key), root3);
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

    const historyMessage = await conversations.send(actor(member), secondGroup,
      packet(root3, secondGroup, member.deviceId, 1, crypto.randomUUID(), "TEXT", "History remains", 2));
    await conversations.leaveGroup(actor(invited), secondGroup);
    await assert.rejects(conversations.close(actor(member), secondGroup), rejectedWith("GROUP_OWNER_REQUIRED"));
    const eventCount = events.length;
    await conversations.close(actor(owner), secondGroup);
    await conversations.close(actor(owner), secondGroup);
    assert.equal(events.length, eventCount + 1);
    assert.deepEqual(new Set(events.at(-1).users), new Set([owner.userId, member.userId, nextFriend.userId]));
    const closed = (await conversations.list(actor(member))).find((item) => item.id === secondGroup);
    assert.equal(closed.status, "CLOSED");
    assert.equal(closed.keyReady, false); // Closing during rotation must not hide old history.
    const historyAfterClose = await conversations.latestMessages(actor(member), secondGroup, 20);
    assert.equal(historyAfterClose.length, 1);
    assert.equal(verifyMessage(root3, secondGroup, historyAfterClose[0]), "History remains");
    assert.equal(historyAfterClose[0].id, historyMessage.id);
    assert.deepEqual(unwrap(member, secondGroup, 1,
      await conversations.keyEnvelope(actor(member), secondGroup, 1)), root3);
    assert.equal((await profiles.groupMemberProfile(actor(member), secondGroup, invited.userId)).id, invited.userId);
    assert.deepEqual((await profiles.peerAvatar(actor(owner), invited.userId)).imageBytes, avatarBytes);
    await assert.rejects(profiles.groupMemberProfile(actor(invited), secondGroup, member.userId), rejectedWith("USER_NOT_FOUND"));
    await assert.rejects(conversations.latestMessages(actor(outsider), secondGroup, 20), rejectedWith("CONVERSATION_ACCESS_DENIED"));
    await assert.rejects(conversations.send(actor(member), secondGroup,
      packet(root3, secondGroup, member.deviceId, 2, crypto.randomUUID(), "TEXT", "Must not send", 2)),
    rejectedWith("CONVERSATION_CLOSED"));
    await assert.rejects(additions.prepare(actor(member), secondGroup,
      { operationId: crypto.randomUUID(), memberUserIds: [invited.userId] }), rejectedWith("GROUP_UNAVAILABLE"));

    // Exercise the seed script's complete prepare/history/stage/commit sequence against the real service.
    const seedGroup = crypto.randomUUID(), seedEpoch = crypto.randomUUID(), seedRoot = crypto.randomBytes(32);
    const tempBase = path.resolve(os.tmpdir());
    const uploadRoot = fs.mkdtempSync(path.join(tempBase, "chatapp-seed-upload-test-"));
    assert.equal(path.dirname(uploadRoot), tempBase);
    const previousStorage = process.env.CHATAPP_STORAGE_ROOT;
    process.env.CHATAPP_STORAGE_ROOT = uploadRoot;
    const attachments = new AttachmentService(db, realtime);
    const sampleAttachmentId = stableUuid(`test|attachment|${seedGroup}|1`);
    try {
      await client.query("INSERT INTO conversations(id,conversation_type,title,owner_user_id) VALUES($1,'GROUP','Seed fixture',$2)", [seedGroup, owner.userId]);
      for (const [person, role] of [[owner, "OWNER"], [member, "MEMBER"]]) {
        await client.query("INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) VALUES($1,$2,$3,1)", [seedGroup, person.userId, role]);
      }
      await conversations.createKeyEpoch(actor(owner), seedGroup, { membershipVersion: 1, epochId: seedEpoch,
        recipientEnvelopes: [owner, member].map(recipient => envelope(seedRoot, seedGroup, seedEpoch, owner.deviceId, 1, recipient)) });
      const request = async (method, uri, _token, body) => {
        const path = new URL(uri, "http://localhost");
        if (method === "GET" && path.pathname.endsWith("/messages")) return conversations.latestMessages(actor(member), seedGroup, 100);
        if (method === "POST" && path.pathname.endsWith("/attachments")) return attachments.initiate(actor(member), seedGroup, body);
        if (method === "PUT" && path.pathname.includes("/chunks/")) {
          const attachmentId = path.pathname.split("/")[2];
          return attachments.uploadChunk(actor(member), attachmentId, 0, crypto.createHash("sha256").update(body).digest("base64url"), body);
        }
        if (method === "POST" && path.pathname.endsWith("/finalize")) return attachments.finalizeUpload(actor(member), path.pathname.split("/")[2]);
        if (method === "POST" && path.pathname.endsWith("/messages")) return conversations.send(actor(member), seedGroup, body);
        if (method === "POST" && path.pathname.endsWith("/member-additions")) return additions.prepare(actor(member), seedGroup, body);
        const operation = path.pathname.match(/member-additions\/([^/]+)/)?.[1];
        if (method === "GET" && path.pathname.endsWith("/history")) return additions.history(actor(member), seedGroup, operation, path.searchParams.get("kind"));
        if (method === "POST" && path.pathname.endsWith("/envelopes")) return additions.stage(actor(member), seedGroup, operation, body);
        if (method === "POST" && path.pathname.endsWith("/commit")) return additions.commit(actor(member), seedGroup, operation);
        throw Error("Unexpected seed request.");
      };
      const sender = { ...member, id: member.userId, index: 1, secretSeed: crypto.randomBytes(32).toString("base64url") };
      const fixture = { id: seedGroup, version: 1, type: "GROUP", root: seedRoot, peers: [sender], peerRoots: new Map([[sender.id, seedRoot]]), targetPresent: false };
      await seedHistory([fixture], { run: "test" }, { id: invited.userId }, new Map([[sender.id, "fixture-token"]]), 2, request);
      await addTargetToGroup(fixture, { run: "test" }, { id: invited.userId }, "test-token", request);
      const addedKey = await conversations.keyEnvelope(actor(invited), seedGroup, 1);
      const receivedRoot = unwrap(invited, seedGroup, 1, addedKey);
      assert.deepEqual(receivedRoot, seedRoot);
      const oldMessages = await conversations.latestMessages(actor(invited), seedGroup, 20);
      assert.equal(oldMessages.length, 2);
      assert.equal(verifyMessage(receivedRoot, seedGroup, oldMessages[0]), demoText(0, sender.index, seedGroup));
      const file = JSON.parse(verifyMessage(receivedRoot, seedGroup, oldMessages[1])).files[0];
      assert.equal(file.attachmentId, sampleAttachmentId);
      const wire = await attachments.downloadChunk(actor(invited), sampleAttachmentId, 0);
      const fileKey = Buffer.from(crypto.hkdfSync("sha256", receivedRoot, Buffer.from(sampleAttachmentId.replaceAll("-", ""), "hex"),
        Buffer.from(`chatapp-v2|attachment-key|${seedGroup}|1|${sampleAttachmentId}`), 16));
      const decipher = crypto.createDecipheriv("aes-128-gcm", fileKey, wire.subarray(0, 12));
      decipher.setAAD(Buffer.from(`chatapp-v1|attachment-chunk|${sampleAttachmentId}|1|0`));
      decipher.setAuthTag(wire.subarray(-16));
      const decrypted = Buffer.concat([decipher.update(wire.subarray(12, -16)), decipher.final()]);
      assert.deepEqual(decrypted, fs.readFileSync(path.join(__dirname, "demo-avatars", "avatar-01.jpg")));
      fileKey.fill(0); receivedRoot.fill(0);
    } finally {
      seedRoot.fill(0);
      if (previousStorage === undefined) delete process.env.CHATAPP_STORAGE_ROOT; else process.env.CHATAPP_STORAGE_ROOT = previousStorage;
      const file = path.join(uploadRoot, "attachments", sampleAttachmentId, "0.bin");
      if (fs.existsSync(file)) fs.unlinkSync(file);
      for (const dir of [path.dirname(file), path.join(uploadRoot, "attachments"), uploadRoot]) {
        if (fs.existsSync(dir)) fs.rmdirSync(dir);
      }
    }
  } finally {
    root1.fill(0);
    root2.fill(0);
    root3.fill(0);
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});
