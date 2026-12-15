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
const { AttachmentService } = require("../src/attachments.ts");
const { CHAT_KEY_NONCE_LIMIT, MAX_ATTACHMENT_CHUNKS } = require("../src/chat-keys.ts");
const { stageGroupCutover } = require("../src/group-key-cutover.ts");

const uuid = crypto.randomUUID;
const hash = (bytes) => crypto.createHash("sha256").update(bytes).digest();
const encoded = (bytes) => bytes.toString("base64url");
const protocolError = (code) => (error) => error?.code === code;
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
  const nonces = Array.from({ length: MAX_ATTACHMENT_CHUNKS + 1 }, () => crypto.randomBytes(12));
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

  await db.query("UPDATE conversation_keys SET nonce_count=$2 WHERE key_id=$1", [keyId, CHAT_KEY_NONCE_LIMIT]);
  await assert.rejects(reserve(a.actor, uuid(), [crypto.randomBytes(12)]), protocolError("CHAT_KEY_CHANGED"));
  const next = await chat.ensureDirectKey(b.actor, conversationId);
  assert.notEqual(next.keyId, keyId);
  assert.notEqual(next.publicSalt, publicSalt);
  assert.notDeepEqual(derive(a, b, next), keyA);
  assert.deepEqual(await chat.keyContext(a.actor, conversationId, keyId), contextA);
  assert.equal(verifyMessage(keyA, conversationId, first.sent), "Một tin nhắn");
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
        const migrations = chatMigrations().filter(file => !/^V(24|25)__/.test(file));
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
      url.password = "isolated-test";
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
      const migrations = chatMigrations();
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
