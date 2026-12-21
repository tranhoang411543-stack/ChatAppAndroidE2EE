"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const ts = require("typescript");
const { Pool } = require("pg");
const { isolatedDatabaseConfig, chatMigrations, applyChatMigration } = require("./chat-test-database.cjs");
const { deviceBundle, directKey, packet, verifyMessage, chunkAad, encrypt, decrypt, envelope, unwrap } = require("./seed-john-e2ee-demo.cjs");
require("reflect-metadata");

require.extensions[".ts"] = (module, filename) => {
  const compiled = ts.transpileModule(fs.readFileSync(filename, "utf8"), { compilerOptions: {
    target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS,
    experimentalDecorators: true, emitDecoratorMetadata: true,
  } });
  module._compile(compiled.outputText, filename);
};
const { DatabaseService } = require("../src/database.ts");
const { AuthService } = require("../src/auth.service.ts");
const { ConversationService } = require("../src/conversations.ts");
const { DirectCallService } = require("../src/direct-calls.ts");
const { AttachmentService } = require("../src/attachments.ts");
const { CHAT_KEY_NONCE_LIMIT, LEGACY_ATTACHMENT_CHUNKS } = require("../src/chat-keys.ts");
const { stageGroupCutover } = require("../src/group-key-cutover.ts");

const uuid = crypto.randomUUID;
const hash = (bytes) => crypto.createHash("sha256").update(bytes).digest();
const encoded = (bytes) => bytes.toString("base64url");
const protocolError = (code) => (error) => error?.code === code;
const migrationVersion = (file) => Number(file.split("__")[0].slice(1));
const ec = () => crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const pem = (key) => key.export({ type: "pkcs8", format: "pem" });

async function addActor(client, name) {
  const actor = { userId: uuid(), deviceId: uuid() };
  const signer = ec(), agreement = ec();
  const agreementKey = pem(agreement.privateKey);
  const bundle = deviceBundle({ ...actor, signingKey: pem(signer.privateKey), agreementKey });
  await client.query(
    "INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) VALUES($1,$2,$3,$3,'fixture','ACTIVE')",
    [actor.userId, name + "@fixture.invalid", name],
  );
  await client.query(
    "INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature,fingerprint,key_version,device_status) " +
    "VALUES($1,$2,'fixture',$3,$4,$5,$6,1,'ACTIVE')",
    [actor.deviceId, actor.userId, bundle.agreement, bundle.signing, bundle.signature, bundle.fingerprint],
  );
  return { actor, signer, account: ec(), bundle, agreementKey };
}

async function prepareLegacyHistory(client, a, b, conversationId, storageRoot) {
  await client.query(
    "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
    "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')",
    [uuid(), a.userId, b.userId],
  );
  await client.query(
    "INSERT INTO conversations(id,conversation_type,owner_user_id,direct_user_low_id,direct_user_high_id,next_sequence) " +
    "VALUES($1,'DIRECT',$2,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),2)",
    [conversationId, a.userId, b.userId],
  );
  await client.query(
    "INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) " +
    "VALUES($1,$2,'OWNER',1),($1,$3,'MEMBER',1)",
    [conversationId, a.userId, b.userId],
  );
  const oldKeyId = uuid(), messageId = uuid(), attachmentId = uuid();
  const ciphertext = crypto.randomBytes(48), nonce = crypto.randomBytes(12);
  const chunkPath = "attachments/" + attachmentId + "/0.bin";
  fs.mkdirSync(path.dirname(path.join(storageRoot, chunkPath)), { recursive: true });
  fs.writeFileSync(path.join(storageRoot, chunkPath), ciphertext);
  await client.query(
    "INSERT INTO conversation_key_epochs(conversation_id,membership_version,epoch_id,created_by_device_id) VALUES($1,1,$2,$3)",
    [conversationId, oldKeyId, a.deviceId],
  );
  await client.query(
    "INSERT INTO encrypted_messages(id,conversation_id,sender_device_id,client_message_id,membership_version,sequence_number," +
    "protocol_version,packet_kind,nonce,ciphertext) VALUES($1,$2,$3,$4,1,1,1,'ATTACHMENT',$5,$6)",
    [messageId, conversationId, a.deviceId, uuid(), nonce, ciphertext],
  );
  await client.query(
    "INSERT INTO attachments(id,conversation_id,uploader_device_id,membership_version,expected_size,expected_chunk_count," +
    "ciphertext_sha256,attachment_status,received_size) VALUES($1,$2,$3,1,$4,1,$5,'READY',$4)",
    [attachmentId, conversationId, a.deviceId, ciphertext.length, hash(ciphertext)],
  );
  await client.query(
    "INSERT INTO attachment_chunks(attachment_id,chunk_index,chunk_size,ciphertext_sha256,relative_path) VALUES($1,0,$2,$3,$4)",
    [attachmentId, ciphertext.length, hash(ciphertext), chunkPath],
  );
  await client.query("INSERT INTO message_attachments(message_id,attachment_id) VALUES($1,$2)", [messageId, attachmentId]);
  return { oldKeyId, messageId, attachmentId, ciphertext, chunkPath };
}

async function verifyDirectChat(db, a, b, outsider, conversationId) {
  const auth = new AuthService(db);
  const realtime = { publishMessage() {}, publishAttachment() {} };
  const chat = new ConversationService(db, realtime, { enqueueNewMessage: async () => {} });
  const files = new AttachmentService(db, realtime);
  assert.equal((await auth.accountEcdhKeyStatus(a.actor)).registered, false);
  await assert.rejects(chat.ensureDirectKey(a.actor, conversationId), protocolError("DIRECT_ACCOUNT_KEY_UNAVAILABLE"));
  for (const { actor, account, signer } of [a, b]) {
    const publicKey = encoded(account.publicKey.export({ format: "der", type: "spki" }));
    const certificate = Buffer.from(["chatapp-v1", "account-ecdh", actor.userId, 1, publicKey].join("|"));
    await auth.registerAccountEcdhKey(actor, { keyVersion: 1, publicKey,
      deviceSignature: encoded(crypto.sign("sha256", certificate, signer.privateKey)) });
    assert.equal((await auth.accountEcdhKeyStatus(actor)).registered, true);
  }
  const [contextA, contextB] = await Promise.all([
    chat.ensureDirectKey(a.actor, conversationId), chat.ensureDirectKey(b.actor, conversationId),
  ]);
  assert.deepEqual(contextA, contextB);
  const { keyId, publicSalt } = contextA;
  assert.deepEqual(await chat.keyContext(b.actor, conversationId, keyId), contextA);
  assert.deepEqual(contextA.accounts.map(account => account.userId), [a.actor.userId, b.actor.userId].sort());
  assert.equal((await db.query("SELECT * FROM conversation_key_envelopes WHERE key_id=$1", [keyId])).rowCount, 0);
  await assert.rejects(chat.keyContext(outsider.actor, conversationId, keyId), protocolError("CONVERSATION_ACCESS_DENIED"));
  const derive = (mine, peer, context) => {
    const cert = context.accounts.find(account => account.userId === peer.actor.userId);
    const remote = crypto.createPublicKey({ key: Buffer.from(cert.accountPublicKey, "base64url"), type: "spki", format: "der" });
    return directKey(pem(mine.account.privateKey), mine.actor.userId, peer.actor.userId, remote,
      conversationId, context.keyId, Buffer.from(context.publicSalt, "base64url"));
  };
  const keyA = derive(a, b, contextA), keyB = derive(b, a, contextB);
  assert.equal(keyA.length, 16);
  assert.deepEqual(keyA, keyB);
  const reserve = (actor, clientMessageId, nonces, attachmentId) => chat.reserveNonces(actor, conversationId, {
    keyId, clientMessageId, nonces: nonces.map(encoded), attachmentId,
  });
  const sendText = async (sender, senderKey, receiverKey, text) => {
    const id = uuid(), nonce = crypto.randomBytes(12);
    const body = packet(senderKey, conversationId, sender.deviceId, id, "TEXT", text, keyId, nonce);
    await assert.rejects(chat.send(sender, conversationId, body), protocolError("CHAT_NONCE_NOT_RESERVED"));
    await reserve(sender, id, [nonce]);
    const sent = await chat.send(sender, conversationId, body);
    assert.equal((await chat.send(sender, conversationId, body)).id, sent.id);
    assert.equal(verifyMessage(receiverKey, conversationId, sent), text);
    await assert.rejects(chat.send(sender, conversationId, { ...body, ciphertext: encoded(crypto.randomBytes(32)) }),
      protocolError("CLIENT_MESSAGE_ID_REUSED"));
    return { sent, nonce };
  };
  const first = await sendText(a.actor, keyA, keyB, "Một tin nhắn");
  assert.equal(first.sent.sequenceNumber, 2);
  await sendText(b.actor, keyB, keyA, "Trả lời từ B");

  const collision = crypto.randomBytes(12);
  const contenders = await Promise.allSettled([
    reserve(a.actor, uuid(), [collision]), reserve(b.actor, uuid(), [collision]),
  ]);
  assert.equal(contenders.filter(result => result.status === "fulfilled").length, 1);
  assert.equal(contenders.find(result => result.status === "rejected").reason.code, "CHAT_NONCE_REUSED");

  const attachmentId = uuid(), clientMessageId = uuid();
  const nonces = Array.from({ length: LEGACY_ATTACHMENT_CHUNKS + 1 }, () => crypto.randomBytes(12));
  await assert.rejects(reserve(b.actor, clientMessageId, [first.nonce, ...nonces.slice(1)], attachmentId),
    protocolError("CHAT_NONCE_REUSED"));
  const { reservationId } = await reserve(a.actor, clientMessageId, nonces, attachmentId);
  const plainChunks = [Buffer.alloc(1024 * 1024 - 28, 42), Buffer.from("Phần cuối của tệp.")];
  const chunks = plainChunks.map((plain, index) => {
    const nonce = nonces[index + 1];
    const aad = chunkAad(conversationId, keyId, a.actor.deviceId, attachmentId, index);
    return Buffer.concat([nonce, encrypt(keyA, nonce, aad, plain)]);
  });
  const expectedSize = chunks.reduce((size, chunk) => size + chunk.length, 0);
  const ciphertextSha256 = encoded(hash(Buffer.concat(chunks)));
  const manifestRequest = { attachmentId, clientMessageId, reservationId, keyId,
    expectedSize, expectedChunkCount: chunks.length, ciphertextSha256 };
  await assert.rejects(files.initiate(b.actor, conversationId, manifestRequest), protocolError("CHAT_NONCE_NOT_RESERVED"));
  assert.equal((await files.initiate(a.actor, conversationId, manifestRequest)).status, "PENDING");
  await assert.rejects(files.uploadChunk(a.actor, attachmentId, 0, encoded(hash(chunks[1])), chunks[0]),
    protocolError("ATTACHMENT_CHUNK_HASH_INVALID"));
  for (const [index, chunk] of chunks.entries()) {
    await files.uploadChunk(a.actor, attachmentId, index, encoded(hash(chunk)), chunk);
  }
  await files.finalizeUpload(a.actor, attachmentId);
  const metadata = JSON.stringify({ kind: "attachment", files: [{ attachmentId, ciphertextSha256, chunkCount: chunks.length }] });
  const attached = packet(keyA, conversationId, a.actor.deviceId, clientMessageId, "ATTACHMENT",
    metadata, keyId, nonces[0], attachmentId);
  const message = await chat.send(a.actor, conversationId, attached);
  assert.equal(verifyMessage(keyB, conversationId, message), metadata);
  assert.equal((await files.manifest(b.actor, attachmentId)).ciphertextSha256, ciphertextSha256);
  await assert.rejects(files.manifest(outsider.actor, attachmentId), protocolError("CONVERSATION_ACCESS_DENIED"));
  const received = [];
  for (const index of plainChunks.keys()) {
    const chunk = await files.downloadChunk(b.actor, attachmentId, index);
    received.push(chunk);
    const aad = chunkAad(conversationId, keyId, a.actor.deviceId, attachmentId, index);
    assert.deepEqual(decrypt(keyB, chunk.subarray(0, 12), aad, chunk.subarray(12)), plainChunks[index]);
  }
  assert.equal(encoded(hash(Buffer.concat(received))), ciphertextSha256);
  assert.equal((await chat.latestMessages(b.actor, conversationId, 20)).length, 3);
  await verifyBatchedAttachment(chat, files, a.actor, b.actor, conversationId, keyId, keyA, keyB);

  await db.query("UPDATE conversation_keys SET nonce_count=$2 WHERE key_id=$1", [keyId, CHAT_KEY_NONCE_LIMIT]);
  await assert.rejects(reserve(a.actor, uuid(), [crypto.randomBytes(12)]), protocolError("CHAT_KEY_CHANGED"));
  const next = await chat.ensureDirectKey(b.actor, conversationId);
  assert.notEqual(next.keyId, keyId);
  assert.notEqual(next.publicSalt, publicSalt);
  assert.notDeepEqual(derive(a, b, next), keyA);
  assert.deepEqual(await chat.keyContext(a.actor, conversationId, keyId), contextA);
  assert.equal(verifyMessage(keyA, conversationId, first.sent), "Một tin nhắn");
}

async function verifyBatchedAttachment(chat, files, sender, receiver, conversationId, keyId, keyA, keyB) {
  const attachmentId = uuid(), clientMessageId = uuid();
  const messageNonce = crypto.randomBytes(12), contextNonce = crypto.randomBytes(12);
  const { reservationId } = await chat.reserveNonces(sender, conversationId, {
    keyId, clientMessageId, attachmentId, chunkedAttachment: true, nonces: [messageNonce, contextNonce].map(encoded),
  });
  const chunkBytes = 1024 * 1024;
  const expectedChunkCount = 102;
  const expectedSize = (expectedChunkCount - 1) * chunkBytes + 29;
  const manifest = { attachmentId, clientMessageId, reservationId, keyId, expectedSize, expectedChunkCount };
  await assert.rejects(files.initiate(sender, conversationId, { ...manifest, ciphertextSha256: encoded(hash(Buffer.alloc(0))) }),
    protocolError("ATTACHMENT_CHUNK_COUNT_INVALID"));

  const nonces = [];
  for (let firstChunkIndex = 0; firstChunkIndex < expectedChunkCount; firstChunkIndex += 32) {
    const batch = Array.from({ length: Math.min(32, expectedChunkCount - firstChunkIndex) }, () => crypto.randomBytes(12));
    const body = { keyId, clientMessageId, attachmentId, reservationId, firstChunkIndex, nonces: batch.map(encoded) };
    await chat.appendAttachmentNonces(sender, conversationId, body);
    if (firstChunkIndex === 0) await chat.appendAttachmentNonces(sender, conversationId, body);
    nonces.push(...batch);
  }
  const digest = crypto.createHash("sha256");
  const chunks = nonces.map((nonce, index) => {
    const length = index === expectedChunkCount - 1 ? 1 : chunkBytes - 28;
    const aad = chunkAad(conversationId, keyId, sender.deviceId, attachmentId, index);
    const chunk = Buffer.concat([nonce, encrypt(keyA, nonce, aad, Buffer.alloc(length, index))]);
    digest.update(chunk);
    return chunk;
  });
  const ciphertextSha256 = encoded(digest.digest());
  assert.equal((await files.initiate(sender, conversationId, { ...manifest, ciphertextSha256 })).status, "PENDING");
  for (const [index, chunk] of chunks.entries()) {
    const response = await files.uploadChunk(sender, attachmentId, index, encoded(hash(chunk)), chunk);
    if (index === expectedChunkCount - 1) assert.equal(response.receivedSize, expectedSize);
  }
  assert.equal((await files.finalizeUpload(sender, attachmentId)).status, "READY");
  const metadata = JSON.stringify({ kind: "attachment", files: [{ attachmentId, ciphertextSha256,
    chunkCount: expectedChunkCount, originalSize: expectedSize - expectedChunkCount * 28, mimeType: "video/mp4", name: "fixture.mp4" }] });
  const message = { ...packet(keyA, conversationId, sender.deviceId, clientMessageId, "ATTACHMENT", metadata,
    keyId, messageNonce, attachmentId), contextNonce: encoded(contextNonce), contextCiphertext: encoded(crypto.randomBytes(40)) };
  await assert.rejects(chat.send(sender, conversationId, { ...message, contextNonce: encoded(nonces[25]) }),
    protocolError("CHAT_NONCE_NOT_RESERVED"));
  const saved = await chat.send(sender, conversationId, message);
  assert.equal(saved.contextNonce, message.contextNonce);
  assert.equal(verifyMessage(keyB, conversationId, saved), metadata);

  await files.abortUpload(sender, attachmentId);
  const received = await files.manifest(receiver, attachmentId);
  assert.equal(received.expectedSize, expectedSize);
  assert.equal(received.expectedChunkCount, expectedChunkCount);
  const receivedDigest = crypto.createHash("sha256");
  for (const [index, ciphertext] of chunks.entries()) {
    const chunk = await files.downloadChunk(receiver, attachmentId, index);
    assert.deepEqual(chunk, ciphertext);
    const aad = chunkAad(conversationId, keyId, sender.deviceId, attachmentId, index);
    assert.deepEqual(decrypt(keyB, chunk.subarray(0, 12), aad, chunk.subarray(12)), Buffer.alloc(chunk.length - 28, index));
    receivedDigest.update(chunk);
  }
  assert.equal(encoded(receivedDigest.digest()), ciphertextSha256);

  const abandonedId = uuid(), abandonedMessageId = uuid();
  const legacyNonces = Array.from({ length: LEGACY_ATTACHMENT_CHUNKS + 2 }, () => crypto.randomBytes(12));
  const legacy = await chat.reserveNonces(sender, conversationId, {
    keyId, attachmentId: abandonedId, clientMessageId: abandonedMessageId, nonces: legacyNonces.map(encoded),
  });
  const pending = {
    keyId, attachmentId: abandonedId, clientMessageId: abandonedMessageId, reservationId: legacy.reservationId,
    expectedSize: 40, expectedChunkCount: 1, ciphertextSha256: encoded(hash(Buffer.alloc(12))),
  };
  await assert.rejects(files.initiate(sender, conversationId, { ...pending,
    expectedSize: LEGACY_ATTACHMENT_CHUNKS * chunkBytes + 29, expectedChunkCount: LEGACY_ATTACHMENT_CHUNKS + 1 }),
    protocolError("ATTACHMENT_CHUNK_COUNT_INVALID"));
  await files.initiate(sender, conversationId, pending);
  const partial = Buffer.concat([legacyNonces[1], Buffer.alloc(28)]);
  await files.uploadChunk(sender, abandonedId, 0, encoded(hash(partial)), partial);
  await files.abortUpload(sender, abandonedId);
  await assert.rejects(files.finalizeUpload(sender, abandonedId), protocolError("ATTACHMENT_NOT_FINALIZABLE"));
}

test("populated cutover preserves old ciphertext and enables the single direct-chat protocol",
  { skip: !process.env.CHATAPP_SEED_TEST_DATABASE_URL }, async () => {
    const config = isolatedDatabaseConfig();
    const pool = new Pool(config);
    const schema = "chatapp_protocol_test_" + crypto.randomBytes(8).toString("hex");
    const storageRoot = fs.mkdtempSync(path.join(os.tmpdir(), "chatapp-protocol-"));
    const conversationId = uuid();
    const previous = { CHATAPP_DB_URL: process.env.CHATAPP_DB_URL, CHATAPP_STORAGE_ROOT: process.env.CHATAPP_STORAGE_ROOT,
      CHATAPP_UNIFIED_CHAT_CUTOVER: process.env.CHATAPP_UNIFIED_CHAT_CUTOVER };
    let db, ownsArchive = false, ownsSchema = false;
    try {
      // Migrations use this exact archive name. Do not run against a database that already has one.
      const archive = await pool.query("SELECT to_regnamespace('chat_before_unified_encryption') AS name");
      assert.equal(archive.rows[0].name, null);
      const client = await pool.connect();
      let a, b, outsider, old;
      try {
        await client.query("BEGIN");
        await client.query("CREATE SCHEMA " + schema);
        await client.query("SET LOCAL search_path TO " + schema);
        const migrations = chatMigrations().filter(file => migrationVersion(file) < 24);
        await client.query("CREATE TABLE flyway_schema_history(installed_rank integer PRIMARY KEY,version varchar(50)," +
          "description text,type varchar(20),script text,checksum integer,installed_by text,execution_time integer,success boolean)");
        for (const [index, file] of migrations.entries()) {
          await applyChatMigration(client, file);
          await client.query("INSERT INTO flyway_schema_history(installed_rank,version,type,script,success) VALUES($1,$2,'SQL',$3,true)",
            [index + 1, file.split("__")[0].slice(1), file]);
        }
        a = await addActor(client, "alice");
        b = await addActor(client, "bob");
        outsider = await addActor(client, "outsider");
        old = await prepareLegacyHistory(client, a.actor, b.actor, conversationId, storageRoot);
        await client.query("COMMIT");
        ownsSchema = true;
      } catch (error) {
        await client.query("ROLLBACK");
        throw error;
      } finally {
        client.release();
      }
      const url = new URL(config.connectionString);
      url.searchParams.set("options", "-c search_path=" + schema);
      process.env.CHATAPP_DB_URL = url.toString();
      process.env.CHATAPP_STORAGE_ROOT = storageRoot;
      delete process.env.CHATAPP_UNIFIED_CHAT_CUTOVER;
      db = new DatabaseService();
      await assert.rejects(db.ready, /Back up PostgreSQL and encrypted attachment storage/);
      await db.onModuleDestroy();
      db = undefined;
      assert.equal((await pool.query("SELECT count(*)::int AS n FROM " + schema + ".encrypted_messages")).rows[0].n, 1);
      process.env.CHATAPP_UNIFIED_CHAT_CUTOVER = "confirmed";
      db = new DatabaseService();
      await db.ready;
      ownsArchive = true;
      assert.equal((await db.query("SELECT * FROM encrypted_messages")).rowCount, 0);
      assert.equal((await db.query("SELECT * FROM attachments")).rowCount, 0);
      const archived = await db.query("SELECT m.id,m.ciphertext,a.attachment_id,c.relative_path FROM " +
        "chat_before_unified_encryption.encrypted_messages m JOIN chat_before_unified_encryption.message_attachments a " +
        "ON a.message_id=m.id JOIN chat_before_unified_encryption.attachment_chunks c ON c.attachment_id=a.attachment_id");
      assert.deepEqual(archived.rows, [{ id: old.messageId, ciphertext: old.ciphertext,
        attachment_id: old.attachmentId, relative_path: old.chunkPath }]);
      const archivedKey = await db.query("SELECT epoch_id FROM chat_before_unified_encryption.conversation_key_epochs");
      assert.equal(archivedKey.rows[0].epoch_id, old.oldKeyId);
      assert.deepEqual(fs.readFileSync(path.join(storageRoot, old.chunkPath)), old.ciphertext);
      await verifyDirectChat(db, a, b, outsider, conversationId);
    } finally {
      await db?.onModuleDestroy();
      if (ownsSchema) await pool.query("DROP SCHEMA " + schema + " CASCADE");
      if (ownsArchive) {
        await pool.query("DROP SCHEMA chat_before_unified_encryption CASCADE");
        await pool.query("DROP SCHEMA chat_before_single_group_key CASCADE");
      }
      await pool.end();
      fs.rmSync(storageRoot, { recursive: true, force: true });
      for (const [name, value] of Object.entries(previous)) {
        if (value === undefined) delete process.env[name];
        else process.env[name] = value;
      }
    }
  });

test("V25 retains the selected group key, imports verified envelopes, and preserves used nonces",
  { skip: !process.env.CHATAPP_SEED_TEST_DATABASE_URL }, async () => {
    const pool = new Pool(isolatedDatabaseConfig());
    const client = await pool.connect();
    const schema = "chatapp_group_cutover_" + crypto.randomBytes(6).toString("hex");
    try {
      await client.query("BEGIN");
      await client.query("CREATE SCHEMA " + schema);
      await client.query("SET LOCAL search_path TO " + schema);
      const migrations = chatMigrations().filter(file => migrationVersion(file) <= 25);
      const latest = migrations.pop();
      for (const file of migrations) await applyChatMigration(client, file, schema + "_archive");

      const owner = await addActor(client, "group-owner"), peer = await addActor(client, "group-peer");
      const conversationId = uuid(), previousKey = uuid(), keyId = uuid(), messageId = uuid();
      const storedMessageId = uuid(), attachmentId = uuid(), reservationId = uuid();
      const oldNonce = crypto.randomBytes(12), oldCiphertext = crypto.randomBytes(40), root = crypto.randomBytes(16);
      const chunkNonce = crypto.randomBytes(12), chunkDigest = crypto.randomBytes(32);
      const chunkPath = `attachments/${attachmentId}/000000.bin`;
      await client.query("INSERT INTO conversations(id,conversation_type,title,owner_user_id,membership_version,group_key_initialized) " +
        "VALUES($1,'GROUP','Upgrade fixture',$2,2,true)", [conversationId, owner.actor.userId]);
      await client.query("INSERT INTO conversation_members(conversation_id,user_id,member_role,joined_membership_version) " +
        "VALUES($1,$2,'OWNER',1),($1,$3,'MEMBER',1)", [conversationId, owner.actor.userId, peer.actor.userId]);
      await client.query("INSERT INTO conversation_key_epochs(conversation_id,membership_version,key_id,created_by_device_id,nonce_count) " +
        "VALUES($1,1,$2,$4,0),($1,2,$3,$4,2)", [conversationId, previousKey, keyId, owner.actor.deviceId]);
      await client.query("UPDATE conversations SET active_key_id=$2 WHERE id=$1", [conversationId, keyId]);
      for (const person of [owner, peer]) {
        await client.query("INSERT INTO conversation_key_envelopes(key_id,recipient_device_id,sender_device_id,hkdf_salt,nonce,encrypted_conversation_key) " +
          "VALUES($1,$2,$3,$4,$5,$6)", [keyId, person.actor.deviceId, owner.actor.deviceId,
          crypto.randomBytes(32), crypto.randomBytes(12), crypto.randomBytes(32)]);
      }
      await client.query("INSERT INTO chat_nonces(key_id,nonce,reservation_id,device_id,client_message_id,attachment_id,ordinal,expires_at) " +
        "VALUES($1,$2,$3,$4,$5,$6,0,now()+interval '1 day'),($1,$7,$3,$4,$5,$6,1,now()+interval '1 day')",
      [keyId, oldNonce, reservationId, owner.actor.deviceId, messageId, attachmentId, chunkNonce]);
      await client.query("INSERT INTO encrypted_messages(id,conversation_id,sender_device_id,client_message_id,membership_version," +
        "sequence_number,packet_kind,nonce,ciphertext,key_id) VALUES($1,$2,$3,$4,2,1,'ATTACHMENT',$5,$6,$7)",
      [storedMessageId, conversationId, owner.actor.deviceId, messageId, oldNonce, oldCiphertext, keyId]);
      await client.query("INSERT INTO attachments(id,conversation_id,uploader_device_id,membership_version,expected_size," +
        "expected_chunk_count,ciphertext_sha256,attachment_status,received_size,finalized_at,key_id,client_message_id,reservation_id) " +
        "VALUES($1,$2,$3,2,40,1,$4,'READY',40,now(),$5,$6,$7)",
      [attachmentId, conversationId, owner.actor.deviceId, chunkDigest, keyId, messageId, reservationId]);
      await client.query("INSERT INTO attachment_chunks(attachment_id,chunk_index,chunk_size,ciphertext_sha256,relative_path) " +
        "VALUES($1,0,40,$2,$3)", [attachmentId, chunkDigest, chunkPath]);
      await client.query("INSERT INTO message_attachments(message_id,attachment_id) VALUES($1,$2)", [storedMessageId, attachmentId]);

      await client.query("SAVEPOINT missing_envelopes");
      await assert.rejects(applyChatMigration(client, latest, schema + "_archive"), /Prepare new-format envelopes/);
      await client.query("ROLLBACK TO SAVEPOINT missing_envelopes");
      const source = { ...owner.actor, agreementKey: owner.agreementKey };
      const recipientEnvelopes = [owner, peer].map(person => ({
        ...envelope(root, conversationId, keyId, source, {
          deviceId: person.actor.deviceId, agreementPublicKey: encoded(person.bundle.agreement),
        }),
        fingerprint: person.bundle.fingerprint,
      }));
      const payload = Buffer.from(JSON.stringify({ conversationId, keyId, senderDeviceId: source.deviceId, recipientEnvelopes }));
      const signature = crypto.sign("sha256", Buffer.concat([Buffer.from("chatapp|single-group-key-cutover|"), payload]),
        owner.signer.privateKey);
      await assert.rejects(stageGroupCutover(client, JSON.stringify([{ payload: encoded(payload),
        signature: encoded(crypto.randomBytes(70)) }])), /Invalid group cutover device signature/);
      await stageGroupCutover(client, JSON.stringify([{ payload: encoded(payload), signature: encoded(signature) }]));
      await applyChatMigration(client, latest, schema + "_archive");

      const keys = await client.query("SELECT key_id,nonce_count FROM conversation_keys WHERE conversation_id=$1", [conversationId]);
      assert.deepEqual(keys.rows, [{ key_id: keyId, nonce_count: 2 }]);
      for (const table of ["encrypted_messages", "attachments", "attachment_chunks", "message_attachments"]) {
        assert.equal((await client.query("SELECT count(*)::int AS n FROM " + table)).rows[0].n, 0);
      }
      const archive = schema + "_archive_single";
      const archived = await client.query("SELECT m.ciphertext,a.id,c.relative_path,c.ciphertext_sha256 " +
        "FROM " + archive + ".encrypted_messages m JOIN " + archive + ".message_attachments l ON l.message_id=m.id " +
        "JOIN " + archive + ".attachments a ON a.id=l.attachment_id JOIN " + archive + ".attachment_chunks c ON c.attachment_id=a.id");
      assert.deepEqual(archived.rows, [{ ciphertext: oldCiphertext, id: attachmentId,
        relative_path: chunkPath, ciphertext_sha256: chunkDigest }]);
      const nonces = await client.query("SELECT nonce,expires_at<=now() AS expired FROM chat_nonces WHERE key_id=$1 ORDER BY ordinal", [keyId]);
      assert.deepEqual(nonces.rows, [{ nonce: oldNonce, expired: true }, { nonce: chunkNonce, expired: true }]);
      const db = { query: (...args) => client.query(...args), tx: work => work(client) };
      const chat = new ConversationService(db, { publishMessage() {} }, { enqueueNewMessage: async () => {} });
      assert.equal((await chat.writableKeyState(peer.actor, conversationId)).keyId, keyId);
      const context = await chat.keyContext(peer.actor, conversationId, keyId);
      const received = unwrap({ ...peer.actor, agreementKey: peer.agreementKey }, conversationId, context);
      assert.deepEqual(received, root);
      const interactionsMigration = chatMigrations().find(file => migrationVersion(file) === 26);
      await applyChatMigration(client, interactionsMigration, schema + "_archive");
      await client.query("SAVEPOINT check_nonce");
      await assert.rejects(chat.reserveNonces(peer.actor, conversationId, {
        keyId, clientMessageId: uuid(), nonces: [encoded(oldNonce)],
      }), protocolError("CHAT_NONCE_REUSED"));
      await client.query("ROLLBACK TO SAVEPOINT check_nonce");
      await client.query("SAVEPOINT check_group_key");
      await assert.rejects(client.query("UPDATE conversations SET active_key_id=NULL WHERE id=$1", [conversationId]),
        protocolError("23514"));
      await client.query("ROLLBACK TO SAVEPOINT check_group_key");
      root.fill(0);
      received.fill(0);
    } finally {
      await client.query("ROLLBACK");
      client.release();
      await pool.end();
    }
  });

test("message interactions preserve history and scope repeated reactions and recalls", {
  skip: !process.env.CHATAPP_SEED_TEST_DATABASE_URL,
}, async () => {
  const pool = new Pool(isolatedDatabaseConfig());
  const client = await pool.connect();
  const schema = "chatapp_interactions_" + crypto.randomBytes(6).toString("hex");
  try {
    await client.query("BEGIN");
    await client.query("CREATE SCHEMA " + schema);
    await client.query("SET LOCAL search_path TO " + schema);
    const migrations = chatMigrations();
    for (const file of migrations.filter(file => migrationVersion(file) < 26)) {
      await applyChatMigration(client, file, schema + "_archive");
    }
    const { actor: a } = await addActor(client, "reaction-alice");
    const { actor: b } = await addActor(client, "reaction-bob");
    const { actor: outsider } = await addActor(client, "reaction-outsider");
    await client.query(
      "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
      "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')", [uuid(), a.userId, b.userId],
    );
    const chats = [];
    for (const type of ["DIRECT", "GROUP"]) {
      const id = uuid(), keyId = uuid(), messageId = uuid(), clientMessageId = uuid();
      const oldNonce = crypto.randomBytes(12), oldCiphertext = crypto.randomBytes(40);
      if (type === "DIRECT") {
        await client.query(
          "INSERT INTO conversations(id,conversation_type,owner_user_id,direct_user_low_id,direct_user_high_id,next_sequence) " +
          "VALUES($1,'DIRECT',$2,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),2)", [id,a.userId,b.userId],
        );
      } else {
        await client.query(
          "INSERT INTO conversations(id,conversation_type,owner_user_id,title,next_sequence) " +
          "VALUES($1,'GROUP',$2,'Interaction group',2)", [id,a.userId],
        );
      }
      await client.query(
        "INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,'OWNER'),($1,$3,'MEMBER')",
        [id, a.userId, b.userId],
      );
      await client.query(
        "INSERT INTO conversation_keys(conversation_id,key_id,created_by_device_id,conversation_type," +
        "direct_salt,direct_accounts,nonce_count) VALUES($1,$2,$3,$4,$5,$6,1)",
        [id, keyId, a.deviceId, type, type === "DIRECT" ? crypto.randomBytes(32) : null, type === "DIRECT" ? "[]" : null],
      );
      await client.query("UPDATE conversations SET active_key_id=$2 WHERE id=$1", [id,keyId]);
      if (type === "GROUP") {
        for (const member of [a,b]) {
          await client.query(
            "INSERT INTO conversation_key_envelopes(key_id,recipient_device_id,sender_device_id,hkdf_salt,nonce,encrypted_conversation_key) " +
            "VALUES($1,$2,$3,$4,$5,$6)", [keyId,member.deviceId,a.deviceId,
              crypto.randomBytes(32),crypto.randomBytes(12),crypto.randomBytes(32)],
          );
        }
      }
      await client.query(
        "INSERT INTO chat_nonces(key_id,nonce,reservation_id,device_id,client_message_id,ordinal,expires_at) " +
        "VALUES($1,$2,$3,$4,$5,0,now()+interval '1 day')", [keyId,oldNonce,uuid(),a.deviceId,clientMessageId],
      );
      await client.query(
        "INSERT INTO encrypted_messages(id,conversation_id,sender_device_id,client_message_id,sequence_number," +
        "packet_kind,nonce,ciphertext,key_id) VALUES($1,$2,$3,$4,1,'TEXT',$5,$6,$7)",
        [messageId,id,a.deviceId,clientMessageId,oldNonce,oldCiphertext,keyId],
      );
      chats.push({ id, keyId, messageId, oldCiphertext });
    }
    for (const file of migrations.filter(file => migrationVersion(file) >= 26)) {
      await applyChatMigration(client, file, schema + "_archive");
    }
    const db = { query: (...args) => client.query(...args), tx: work => work(client) };
    const reactionEvents = [];
    const recallEvents = [];
    const chat = new ConversationService(db, {
      publishMessage() {}, publishMessageReaction(...event) { reactionEvents.push(event); },
      publishMessageRecall(...event) { recallEvents.push(event); },
      publishConversationSettingsChanged() {},
    }, { enqueueNewMessage: async () => {} });

    for (const [index, { id, keyId, messageId, oldCiphertext }] of chats.entries()) {
      const unrelated = chats[1 - index].messageId;
      const summary = async actor => (await chat.list(actor)).find(conversation => conversation.id === id);
      assert.equal((await summary(b)).unreadCount, 0, "existing history starts at the migration read cursor");
      const [old] = await chat.latestMessages(b, id, 1);
      assert.equal(old.id, messageId);
      assert.equal(old.ciphertext, encoded(oldCiphertext));
      assert.equal(old.contextNonce, undefined);

      const clientMessageId = uuid();
      const [nonce, contextNonce] = [encoded(crypto.randomBytes(12)), encoded(crypto.randomBytes(12))];
      await chat.reserveNonces(b, id, { keyId, clientMessageId, nonces: [nonce, contextNonce] });
      const reply = {
        keyId, clientMessageId, packetKind: "TEXT", nonce, contextNonce,
        ciphertext: encoded(crypto.randomBytes(30)), contextCiphertext: encoded(crypto.randomBytes(50)),
      };
      await assert.rejects(chat.send(b, id, { ...reply, contextNonce: nonce }), protocolError("CHAT_NONCE_NOT_RESERVED"));
      const saved = await chat.send(b, id, reply);
      assert.deepEqual(await chat.send(b, id, reply), saved);
      assert.equal((await summary(a)).unreadCount, 1);
      assert.equal((await summary(b)).unreadCount, 0, "the sender must not count their own message");
      await assert.rejects(chat.updateSettings(outsider, id, { readThroughSequence: saved.sequenceNumber }),
        protocolError("CONVERSATION_ACCESS_DENIED"));
      await chat.updateSettings(a, id, { notificationsMuted: true });
      assert.equal((await summary(a)).unreadCount, 1, "muting must not clear unread messages");
      if (index === 0) {
        const read = await chat.updateSettings(a, id, { readThroughSequence: saved.sequenceNumber + 10 });
        assert.equal(read.readThroughSequence, saved.sequenceNumber, "a read cannot include future messages");
        const stale = await chat.updateSettings(a, id, { readThroughSequence: 1 });
        assert.equal(stale.readThroughSequence, saved.sequenceNumber, "a delayed read cannot move the cursor backward");
        assert.equal((await summary(a)).unreadCount, 0);
        assert.equal((await summary(b)).settings.readThroughSequence, 1, "reading must be private to the member");
      }
      await assert.rejects(chat.send(b, id, { ...reply, contextCiphertext: encoded(crypto.randomBytes(50)) }),
        protocolError("CLIENT_MESSAGE_ID_REUSED"));
      const [, received] = await chat.latestMessages(a, id, 2);
      assert.equal(received.contextNonce, contextNonce);
      assert.equal(received.contextCiphertext, reply.contextCiphertext);

      async function reserveReaction(actor, target) {
        const packet = {
          keyId, clientMessageId: uuid(), nonce: encoded(crypto.randomBytes(12)), ciphertext: encoded(crypto.randomBytes(17)),
        };
        await chat.reserveNonces(actor, id, {
          keyId, clientMessageId: packet.clientMessageId, reactionMessageId: target, nonces: [packet.nonce],
        });
        return packet;
      }
      await assert.rejects(reserveReaction(b, unrelated), protocolError("MESSAGE_NOT_FOUND"));
      await assert.rejects(reserveReaction(outsider, messageId), protocolError("CONVERSATION_ACCESS_DENIED"));
      await assert.rejects(chat.reactions(outsider, id, [messageId]), protocolError("CONVERSATION_ACCESS_DENIED"));
      const first = await reserveReaction(b, messageId);
      await assert.rejects(chat.send(b, id, { ...first, packetKind: "TEXT" }), protocolError("CHAT_NONCE_NOT_RESERVED"));
      await assert.rejects(chat.react(b, id, saved.id, first), protocolError("CHAT_NONCE_NOT_RESERVED"));
      const added = await chat.react(b, id, messageId, first);
      assert.equal(added.revision, 1);
      assert.equal(added.userId, b.userId);
      assert.deepEqual(await chat.react(b, id, messageId, first), added);
      const next = await reserveReaction(b, messageId);
      const changed = await chat.react(b, id, messageId, next);
      assert.equal(changed.revision, 2);
      assert.deepEqual(await chat.react(b, id, messageId, first), changed);
      assert.deepEqual(await chat.reactions(a, id, [messageId, unrelated]), [changed]);
      assert.deepEqual(reactionEvents.slice(-2).map(([cid, mid, users]) => [cid, mid, users.sort()]),
        [[id, messageId, [a.userId, b.userId].sort()], [id, messageId, [a.userId, b.userId].sort()]]);

      await assert.rejects(chat.reactionEvents(outsider, id, [messageId], 0), protocolError("CONVERSATION_ACCESS_DENIED"));
      const firstTap = await reserveReaction(b, messageId);
      const secondTap = await reserveReaction(b, messageId);
      const otherTap = await reserveReaction(a, messageId);
      const firstAddedTap = await chat.react(b, id, messageId, firstTap, true);
      const secondAddedTap = await chat.react(b, id, messageId, secondTap, true);
      const otherAddedTap = await chat.react(a, id, messageId, otherTap, true);
      assert.equal(firstAddedTap.revision, 3);
      assert.equal(secondAddedTap.revision, 4);
      assert.equal(otherAddedTap.revision, 1);
      assert.deepEqual(await chat.react(b, id, messageId, firstTap, true), firstAddedTap);
      await assert.rejects(chat.react(b, id, messageId, { ...firstTap, ciphertext: encoded(crypto.randomBytes(17)) }, true),
        protocolError("CLIENT_MESSAGE_ID_REUSED"));
      const allReactions = { reactions: [changed, firstAddedTap, secondAddedTap, otherAddedTap], nextAfter: null };
      assert.deepEqual(await chat.reactionEvents(a, id, [messageId, unrelated], 0), allReactions);
      assert.deepEqual(await chat.reactionEvents(b, id, [messageId], 0), allReactions);
      const legacyView = (await chat.reactions(a, id, [messageId])).find(reaction => reaction.userId === b.userId);
      assert.equal(legacyView.clientMessageId, secondTap.clientMessageId);
      const { rows: [cursor] } = await client.query(
        "SELECT event_sequence FROM message_reaction_events WHERE client_message_id=$1", [firstTap.clientMessageId],
      );
      assert.deepEqual(await chat.reactionEvents(a, id, [messageId], Number(cursor.event_sequence)),
        { reactions: [secondAddedTap, otherAddedTap], nextAfter: null });

      await assert.rejects(chat.recall(a, id, saved.id), protocolError("MESSAGE_RECALL_SENDER_REQUIRED"));
      await assert.rejects(chat.recall(b, id, messageId), protocolError("MESSAGE_RECALL_SENDER_REQUIRED"));
      await assert.rejects(chat.recall(outsider, id, messageId), protocolError("CONVERSATION_ACCESS_DENIED"));
      await assert.rejects(chat.recall(a, id, unrelated), protocolError("MESSAGE_NOT_FOUND"));
      const recalledReply = await chat.recall(b, id, saved.id);
      assert.deepEqual(await chat.recall(b, id, saved.id), recalledReply);
      assert.equal((await summary(a)).unreadCount, 0, "recalled replies must not count as unread");
      const recalledOriginal = await chat.recall(a, id, messageId);
      assert.deepEqual(await chat.recallsAfter(b, id, 0), [recalledReply, recalledOriginal]);
      assert.deepEqual(await chat.recallsAfter(b, id, recalledReply.sequence), [recalledOriginal]);
      await assert.rejects(chat.recallsAfter(outsider, id, 0), protocolError("CONVERSATION_ACCESS_DENIED"));
      const [, tombstone] = await chat.latestMessages(a, id, 2);
      assert.equal(tombstone.id, saved.id);
      assert.equal(tombstone.sequenceNumber, saved.sequenceNumber);
      assert.equal(tombstone.recalledAt, recalledReply.recalledAt);
      assert.equal(tombstone.ciphertext, "");
      assert.equal(tombstone.contextCiphertext, undefined);
      assert.deepEqual(await chat.send(b, id, reply), tombstone);
      await assert.rejects(chat.send(b, id, { ...reply, ciphertext: encoded(crypto.randomBytes(30)) }),
        protocolError("CLIENT_MESSAGE_ID_REUSED"));
      await assert.rejects(reserveReaction(b, messageId), protocolError("MESSAGE_RECALLED"));
      assert.deepEqual(await chat.reactions(a, id, [messageId]), []);
      assert.deepEqual(await chat.reactionEvents(a, id, [messageId], 0), { reactions: [], nextAfter: null });
      assert.deepEqual(recallEvents.slice(-2).map(([cid, mid, users]) => [cid, mid, [...users].sort()]),
        [[id, saved.id, [a.userId, b.userId].sort()], [id, messageId, [a.userId, b.userId].sort()]]);

      if (index === 1) {
        const attachmentId = uuid(), uploadId = uuid();
        const nonces = Array.from({ length: LEGACY_ATTACHMENT_CHUNKS + 2 }, () => encoded(crypto.randomBytes(12)));
        const reservation = await chat.reserveNonces(a, id, { keyId, clientMessageId: uploadId, attachmentId, nonces });
        await client.query(
          "INSERT INTO attachments(id,conversation_id,uploader_device_id,key_id,client_message_id,reservation_id," +
          "expected_size,expected_chunk_count,ciphertext_sha256,attachment_status,received_size,finalized_at) " +
          "VALUES($1,$2,$3,$4,$5,$6,40,1,$7,'READY',40,now())",
          [attachmentId, id, a.deviceId, keyId, uploadId, reservation.reservationId, crypto.randomBytes(32)],
        );
        const attachments = new AttachmentService(db, {});
        const posted = await chat.send(a, id, {
          keyId, clientMessageId: uploadId, nonce: nonces[0], ciphertext: encoded(crypto.randomBytes(40)),
          attachmentIds: [attachmentId], packetKind: "ATTACHMENT", contextNonce: nonces[LEGACY_ATTACHMENT_CHUNKS + 1],
          contextCiphertext: encoded(crypto.randomBytes(40)),
        });
        assert.equal((await attachments.manifest(b, attachmentId)).id, attachmentId);
        await chat.recall(a, id, posted.id);
        await assert.rejects(attachments.manifest(b, attachmentId), protocolError("ATTACHMENT_NOT_FOUND"));
        assert.deepEqual((await chat.latestMessages(b, id, 1))[0].attachmentIds, []);
      }
    }
    assert.equal(reactionEvents.length, 10);
    assert.equal(recallEvents.length, 5);
  } finally {
    await client.query("ROLLBACK");
    client.release();
    await pool.end();
  }
});

test("startup repairs the provisional V34 constraint for chunked attachment reservations", {
  skip: !process.env.CHATAPP_SEED_TEST_DATABASE_URL,
}, async () => {
  const config = isolatedDatabaseConfig();
  const admin = new Pool(config);
  const schema = "chatapp_nonce_upgrade_" + crypto.randomBytes(6).toString("hex");
  const archive = schema + "_archive";
  const storage = fs.mkdtempSync(path.join(os.tmpdir(), "chatapp-nonce-upgrade-"));
  const previousUrl = process.env.CHATAPP_DB_URL;
  const previousStorage = process.env.CHATAPP_STORAGE_ROOT;
  const keyId = uuid(), conversationId = uuid(), priorReservationId = uuid();
  let db, sender;
  try {
    const setup = await admin.connect();
    try {
      await setup.query("BEGIN");
      await setup.query("CREATE SCHEMA " + schema);
      await setup.query("SET LOCAL search_path TO " + schema);
      await setup.query("CREATE TABLE flyway_schema_history(installed_rank integer PRIMARY KEY,version varchar(50)," +
          "description varchar(200),type varchar(20),script varchar(1000),checksum integer,installed_by varchar(100)," +
          "installed_on timestamp DEFAULT now(),execution_time integer,success boolean)");
      for (const file of chatMigrations().filter(name => migrationVersion(name) <= 34)) {
        const version = migrationVersion(file);
        if (version === 34) {
          await setup.query("ALTER TABLE chat_nonces DROP CONSTRAINT chk_chat_nonce_ordinal," +
            "ADD CONSTRAINT chk_chat_nonce_ordinal CHECK ((attachment_id IS NULL AND ordinal BETWEEN 0 AND 1) OR " +
            "(attachment_id IS NOT NULL AND ordinal BETWEEN 0 AND 101))");
        } else await applyChatMigration(setup, file, archive);
        await setup.query("INSERT INTO flyway_schema_history(installed_rank,version,type,script,success) " +
          "VALUES($1,$2,'SQL',$3,true)", [version, String(version), file]);
      }
      await setup.query("INSERT INTO backend_maintenance_actions(action_key) VALUES('demo_account_reset_attachment_storage_v10')");
      sender = (await addActor(setup, "nonce-upgrade-sender")).actor;
      const recipient = (await addActor(setup, "nonce-upgrade-recipient")).actor;
      await setup.query("INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
        "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')",
        [uuid(), sender.userId, recipient.userId]);
      await setup.query("INSERT INTO conversations(id,conversation_type,owner_user_id,direct_user_low_id,direct_user_high_id) " +
        "VALUES($1,'DIRECT',$2,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid))",
        [conversationId, sender.userId, recipient.userId]);
      await setup.query("INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,'OWNER'),($1,$3,'MEMBER')",
        [conversationId, sender.userId, recipient.userId]);
      await setup.query("INSERT INTO conversation_keys(key_id,conversation_id,conversation_type,created_by_device_id,direct_salt,direct_accounts) " +
        "VALUES($1,$2,'DIRECT',$3,$4,'[]')", [keyId, conversationId, sender.deviceId, crypto.randomBytes(32)]);
      await setup.query("UPDATE conversations SET active_key_id=$2 WHERE id=$1", [conversationId, keyId]);
      await setup.query("INSERT INTO chat_nonces(key_id,nonce,reservation_id,device_id,client_message_id,attachment_id,ordinal,expires_at) " +
        "VALUES($1,$2,$3,$4,$5,$6,101,now()+interval '1 day')",
        [keyId, crypto.randomBytes(12), priorReservationId, sender.deviceId, uuid(), uuid()]);
      await setup.query("COMMIT");
    } finally {
      await setup.query("ROLLBACK");
      setup.release();
    }

    const url = new URL(config.connectionString);
    url.searchParams.set("options", "-c search_path=" + schema);
    process.env.CHATAPP_DB_URL = url.toString();
    process.env.CHATAPP_STORAGE_ROOT = storage;
    db = new DatabaseService();
    await db.ready;

    const conversations = new ConversationService(db, {}, {});
    const attachmentId = uuid(), clientMessageId = uuid();
    const { reservationId } = await conversations.reserveNonces(sender, conversationId, {
      keyId, attachmentId, clientMessageId, chunkedAttachment: true,
      nonces: Array.from({ length: 2 }, () => encoded(crypto.randomBytes(12))),
    });
    for (let firstChunkIndex = 0; firstChunkIndex < 128; firstChunkIndex += 32) {
      await conversations.appendAttachmentNonces(sender, conversationId, {
        keyId, attachmentId, clientMessageId, reservationId, firstChunkIndex,
        nonces: Array.from({ length: 32 }, () => encoded(crypto.randomBytes(12))),
      });
    }
    const { rows: [range] } = await db.query("SELECT min(ordinal) AS first, max(ordinal) AS last, " +
      "pg_typeof(min(ordinal))::text AS type FROM chat_nonces WHERE reservation_id=$1", [reservationId]);
    assert.deepEqual(range, { first: -1, last: 128, type: "integer" });
    assert.deepEqual((await db.query("SELECT ordinal FROM chat_nonces WHERE reservation_id=$1", [priorReservationId])).rows,
      [{ ordinal: 101 }]);
    assert.deepEqual((await db.query("SELECT version FROM flyway_schema_history WHERE version IN ('34','35') " +
      "AND success ORDER BY version")).rows, [{ version: "34" }, { version: "35" }]);
  } finally {
    if (db) await db.onModuleDestroy();
    await admin.query("DROP SCHEMA IF EXISTS " + schema + ", " + archive + ", " + archive + "_single CASCADE");
    await admin.end();
    fs.rmSync(storage, { recursive: true, force: true });
    if (previousUrl === undefined) delete process.env.CHATAPP_DB_URL;
    else process.env.CHATAPP_DB_URL = previousUrl;
    if (previousStorage === undefined) delete process.env.CHATAPP_STORAGE_ROOT;
    else process.env.CHATAPP_STORAGE_ROOT = previousStorage;
  }
});

test("Direct calls preserve call results in the chat timeline, including a busy recipient", {
  skip: !process.env.CHATAPP_SEED_TEST_DATABASE_URL,
}, async () => {
  const config = isolatedDatabaseConfig();
  const admin = new Pool(config);
  const schema = "chatapp_calls_" + crypto.randomBytes(6).toString("hex");
  const archive = schema + "_archive";
  let pool;
  try {
    const setup = await admin.connect();
    let alice, bob, carol, direct, otherDirect, group, legacyHistoryId;
    try {
      await setup.query("BEGIN");
      await setup.query("CREATE SCHEMA " + schema);
      await setup.query("SET LOCAL search_path TO " + schema);
      const migrations = chatMigrations();
      for (const file of migrations.filter(file => migrationVersion(file) < 30)) {
        await applyChatMigration(setup, file, archive);
      }
      alice = (await addActor(setup, "call-alice")).actor;
      bob = (await addActor(setup, "call-bob")).actor;
      carol = (await addActor(setup, "call-carol")).actor;

      async function directConversation(first, second) {
        const id = uuid(), keyId = uuid();
        await setup.query(
          "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) " +
          "VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')",
          [uuid(), first.userId, second.userId],
        );
        await setup.query(
          "INSERT INTO conversations(id,conversation_type,owner_user_id,direct_user_low_id,direct_user_high_id) " +
          "VALUES($1,'DIRECT',$2,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid))",
          [id, first.userId, second.userId],
        );
        await setup.query(
          "INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,'OWNER'),($1,$3,'MEMBER')",
          [id, first.userId, second.userId],
        );
        await setup.query(
          "INSERT INTO conversation_keys(key_id,conversation_id,conversation_type,created_by_device_id,direct_salt,direct_accounts) " +
          "VALUES($1,$2,'DIRECT',$3,$4,'[]')", [keyId, id, first.deviceId, crypto.randomBytes(32)],
        );
        await setup.query("UPDATE conversations SET active_key_id=$2 WHERE id=$1", [id, keyId]);
        return { id, keyId };
      }
      direct = await directConversation(alice, bob);
      otherDirect = await directConversation(bob, carol);
      group = uuid();
      await setup.query("INSERT INTO conversations(id,conversation_type,owner_user_id,title) VALUES($1,'GROUP',$2,'Call group')",
        [group, alice.userId]);
      await setup.query("INSERT INTO conversation_members(conversation_id,user_id,member_role) VALUES($1,$2,'OWNER')",
        [group, alice.userId]);

      legacyHistoryId = uuid();
      await setup.query(
        "INSERT INTO direct_call_history(id,conversation_id,sender_device_id,sequence_number,media_kind,outcome,created_at) " +
        "VALUES($1,$2,$3,1,'AUDIO','MISSED',now())", [legacyHistoryId, otherDirect.id, bob.deviceId],
      );
      await setup.query("UPDATE conversations SET next_sequence=2 WHERE id=$1", [otherDirect.id]);
      for (const file of migrations.filter(file => migrationVersion(file) >= 30)) {
        await applyChatMigration(setup, file, archive);
      }
      await setup.query("COMMIT");
    } finally {
      await setup.query("ROLLBACK");
      setup.release();
    }

    const url = new URL(config.connectionString);
    url.searchParams.set("options", "-c search_path=" + schema);
    pool = new Pool({ ...config, connectionString: url.toString() });
    const notices = [];
    const historyNotices = [];
    const callPushes = [];
    const db = {
      query: (...args) => pool.query(...args),
      tx: async work => {
        const client = await pool.connect();
        try {
          await client.query("BEGIN");
          const result = await work(client);
          await client.query("COMMIT");
          return result;
        } catch (error) {
          await client.query("ROLLBACK");
          throw error;
        } finally {
          client.release();
        }
      },
    };
    const calls = new DirectCallService(db, {
      publishDirectCall: (...event) => notices.push(event),
      publishMessage: (...event) => historyNotices.push(event),
    }, { sendDirectCall: async event => { callPushes.push(event); } });
    const chats = new ConversationService(db, { publishMessage() {} }, { enqueueNewMessage: async () => {} });
    const nonce = encoded(crypto.randomBytes(12));
    const clientMessageId = uuid();
    await chats.reserveNonces(alice, direct.id, { keyId: direct.keyId, clientMessageId, nonces: [nonce] });
    const original = await chats.send(alice, direct.id, {
      keyId: direct.keyId, clientMessageId, packetKind: "TEXT", nonce, ciphertext: encoded(crypto.randomBytes(30)),
    });
    const packet = () => encoded(crypto.randomBytes(60));
    const request = (conversation, mediaKind) =>
      ({ callId: uuid(), conversationId: conversation.id, keyId: conversation.keyId, mediaKind, offer: packet() });
    const [priorHistory] = await chats.latestMessages(bob, otherDirect.id, 1, true);
    assert.equal(priorHistory.id, legacyHistoryId);
    assert.equal(priorHistory.callHistory.outcome, "MISSED");
    await assert.rejects(calls.start(bob, { ...request(otherDirect, "AUDIO"), callId: legacyHistoryId }),
      protocolError("CALL_ID_REUSED"));
    await assert.rejects(calls.start(alice, { ...request(direct, "AUDIO"), conversationId: group }),
      protocolError("DIRECT_CALL_REQUIRED"));
    await assert.rejects(calls.start(carol, request(direct, "VIDEO")), protocolError("CONVERSATION_ACCESS_DENIED"));

    const invite = request(direct, "VIDEO");
    const ringing = await calls.start(alice, invite);
    assert.deepEqual(await chats.latestMessages(bob, direct.id, 100, true), [original]);
    assert.equal(ringing.state, "RINGING");
    assert.equal(ringing.mediaKind, "VIDEO");
    assert.equal(ringing.offer, invite.offer);
    assert.equal(ringing.calleeDeviceId, bob.deviceId);
    assert.deepEqual(await calls.start(alice, invite), ringing);
    assert.equal(notices.length, 1);
    assert.deepEqual(callPushes, [{
      event: "call.incoming", callId: invite.callId, userId: bob.userId, deviceId: bob.deviceId,
      expiresAt: new Date(ringing.expiresAtEpochMillis),
    }]);
    assert.deepEqual(notices[0].slice(2), [[alice.userId, bob.userId], [alice.deviceId, bob.deviceId]]);
    assert.deepEqual((await calls.incoming(bob)).call, ringing);
    assert.equal((await calls.incoming(carol)).call, null);
    await assert.rejects(calls.refresh(carol, invite.callId), protocolError("CALL_NOT_FOUND"));
    await assert.rejects(calls.end(alice, invite.callId, { declineRingingOnly: true }),
      protocolError("CALL_CALLEE_REQUIRED"));
    await assert.rejects(calls.answer(alice, invite.callId, { answer: packet() }), protocolError("CALL_CALLEE_REQUIRED"));
    await assert.rejects(calls.start(bob, request(otherDirect, "AUDIO")), protocolError("CALL_BUSY"));

    const answer = packet();
    const active = await calls.answer(bob, invite.callId, { answer });
    assert.equal(active.state, "ACTIVE");
    assert.equal(active.answer, answer);
    await calls.end(bob, invite.callId, { declineRingingOnly: true });
    assert.deepEqual(await calls.refresh(alice, invite.callId), active);
    assert.deepEqual(await calls.answer(bob, invite.callId, { answer }), active);
    await assert.rejects(calls.answer(bob, invite.callId, { answer: packet() }), protocolError("CALL_ALREADY_ANSWERED"));

    // Bob's call with Alice stays active while Carol attempts audio and video calls with Bob.
    const noticesBeforeBusy = notices.length;
    let lastBusySequence = priorHistory.sequenceNumber;
    for (const mediaKind of ["AUDIO", "VIDEO"]) {
      const busyInvite = request(otherDirect, mediaKind);
      const attempts = await Promise.all([calls.start(carol, busyInvite), calls.start(carol, busyInvite)]);
      const [busyCall] = attempts;
      assert.equal(busyCall.state, "ENDED");
      assert.equal(busyCall.endReason, "RECIPIENT_BUSY");
      assert.equal(busyCall.offer, undefined);
      assert.equal(busyCall.answer, undefined);
      assert.deepEqual(attempts[1], busyCall);
      assert.deepEqual(await calls.refresh(carol, busyInvite.callId), busyCall);
      await calls.end(carol, busyInvite.callId);
      const [history] = await chats.latestMessages(carol, otherDirect.id, 1, true);
      assert.equal(history.senderUserId, carol.userId);
      assert.deepEqual(history.callHistory, { mediaKind, outcome: "FAILED", reason: "RECIPIENT_BUSY" });
      assert.deepEqual(await chats.messagesAfter(bob, otherDirect.id, lastBusySequence, true), [history]);
      lastBusySequence = history.sequenceNumber;
      assert.deepEqual(historyNotices.filter(event => event[0] === history.id), [
        [history.id, otherDirect.id, [carol.userId, bob.userId]],
      ]);
    }
    assert.equal(notices.length, noticesBeforeBusy);
    assert.deepEqual(await calls.incoming(bob), { call: null });
    assert.deepEqual(await calls.refresh(bob, invite.callId), active);

    await pool.query("UPDATE direct_calls SET callee_seen_at=now()-interval '80 seconds' WHERE id=$1", [invite.callId]);
    assert.equal((await calls.refresh(alice, invite.callId)).state, "EXPIRED");
    await calls.end(alice, invite.callId);
    const ended = await calls.refresh(bob, invite.callId);
    assert.equal(ended.state, "ENDED");
    assert.equal(ended.offer, undefined);
    assert.equal(ended.answer, undefined);
    const [failed] = await chats.latestMessages(bob, direct.id, 1, true);
    assert.deepEqual(failed.callHistory, { mediaKind: "VIDEO", outcome: "FAILED" });

    const overlapping = await Promise.all([
      calls.start(alice, request(direct, "AUDIO")),
      calls.start(carol, request(otherDirect, "VIDEO")),
    ]);
    const winner = overlapping.find(call => call.state === "RINGING");
    const busy = overlapping.find(call => call.state === "ENDED");
    assert.ok(winner);
    assert.equal(busy?.endReason, "RECIPIENT_BUSY");
    assert.deepEqual((await calls.incoming(bob)).call, winner);
    await calls.end(bob, winner.id, { declineRingingOnly: true });
    await calls.end(bob, winner.id, { declineRingingOnly: true });
    assert.equal((await calls.refresh(winner.callerUserId === alice.userId ? alice : carol, winner.id)).state, "DECLINED");
    assert.equal(callPushes.filter(event => event.event === "call.finished" && event.callId === winner.id).length, 1);
    const [declined] = await chats.latestMessages(bob, winner.conversationId, 1, true);
    assert.equal(declined.callHistory.outcome, "DECLINED");

    const timed = await calls.start(alice, request(direct, "AUDIO"));
    await pool.query("UPDATE direct_calls SET expires_at=now()-interval '1 second' WHERE id=$1", [timed.id]);
    assert.equal((await calls.incoming(bob)).call, null);
    await assert.rejects(calls.answer(bob, timed.id, { answer: packet() }), protocolError("CALL_ENDED"));
    await calls.expirePendingCalls();
    const [missed] = await chats.latestMessages(bob, direct.id, 1, true);
    assert.deepEqual(missed.callHistory, { mediaKind: "AUDIO", outcome: "MISSED" });
    assert.equal((await calls.refresh(alice, timed.id)).state, "EXPIRED");

    const cancelledInvite = request(direct, "VIDEO");
    await calls.start(alice, cancelledInvite);
    await calls.end(alice, cancelledInvite.callId);
    await calls.end(bob, cancelledInvite.callId);
    const [cancelled] = await chats.latestMessages(bob, direct.id, 1, true);
    assert.deepEqual(cancelled.callHistory, { mediaKind: "VIDEO", outcome: "CANCELLED" });
    assert.equal(cancelled.senderUserId, alice.userId);
    assert.notEqual(cancelled.id, cancelledInvite.callId);
    assert.equal(cancelled.ciphertext, undefined);
    assert.equal(cancelled.keyId, undefined);
    assert.ok(historyNotices.some(event => event[0] === cancelled.id && event[1] === direct.id
      && event[2].includes(alice.userId) && event[2].includes(bob.userId)));

    const completedInvite = request(direct, "AUDIO");
    await calls.start(bob, completedInvite);
    await calls.answer(alice, completedInvite.callId, { answer: packet() });
    await calls.refresh(bob, completedInvite.callId, { connected: true });
    await pool.query("UPDATE direct_calls SET connected_at=now()-interval '42 seconds' WHERE id=$1", [completedInvite.callId]);
    await Promise.all([calls.end(alice, completedInvite.callId), calls.end(bob, completedInvite.callId)]);
    const [completed] = await chats.latestMessages(alice, direct.id, 1, true);
    assert.equal(completed.callHistory.outcome, "COMPLETED");
    assert.equal(completed.callHistory.mediaKind, "AUDIO");
    assert.equal(completed.senderUserId, bob.userId);
    assert.ok(completed.callHistory.durationSeconds >= 42 && completed.callHistory.durationSeconds < 46);
    assert.deepEqual(await chats.messagesAfter(bob, direct.id, cancelled.sequenceNumber, true), [completed]);
    assert.deepEqual(await chats.messagesBefore(bob, direct.id, completed.sequenceNumber, 1, true), [cancelled]);
    assert.equal((await chats.list(alice, true)).find(chat => chat.id === direct.id).latestMessage.id, completed.id);
    assert.deepEqual(await chats.messagesAfter(alice, direct.id, 0), [original]);
    await assert.rejects(chats.latestMessages(carol, direct.id, 5, true), protocolError("CONVERSATION_ACCESS_DENIED"));

    const earlyInvite = request(direct, "VIDEO");
    await assert.rejects(calls.cancelBeforeRinging(carol, earlyInvite), protocolError("CONVERSATION_ACCESS_DENIED"));
    await calls.cancelBeforeRinging(alice, earlyInvite);
    await calls.cancelBeforeRinging(alice, earlyInvite);
    await assert.rejects(calls.start(alice, earlyInvite), protocolError("CALL_ID_REUSED"));
    assert.deepEqual(await calls.incoming(bob), { call: null });
    const [earlyCancel] = await chats.messagesAfter(bob, direct.id, completed.sequenceNumber, true);
    assert.deepEqual(earlyCancel.callHistory, { mediaKind: "VIDEO", outcome: "CANCELLED" });
    assert.equal(historyNotices.filter(event => event[0] === earlyCancel.id).length, 1);

    await pool.query("UPDATE direct_calls SET expires_at=now()-interval '6 minutes' WHERE id=$1", [cancelledInvite.callId]);
    await calls.expirePendingCalls();
    await assert.rejects(calls.refresh(alice, cancelledInvite.callId), protocolError("CALL_NOT_FOUND"));
    await assert.rejects(calls.start(alice, cancelledInvite), protocolError("CALL_ID_REUSED"));
    assert.deepEqual(await chats.messagesBefore(alice, direct.id, completed.sequenceNumber, 1, true), [cancelled]);
  } finally {
    if (pool) await pool.end();
    await admin.query("DROP SCHEMA IF EXISTS " + schema + ", " + archive + ", " + archive + "_single CASCADE");
    await admin.end();
  }
});
