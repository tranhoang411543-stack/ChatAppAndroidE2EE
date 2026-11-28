"use strict";

// Uses a uniquely named schema; never touches account or conversation data in public.
const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");
const ts = require("typescript");
const dotenv = require("dotenv");
const { Pool } = require("pg");
const { plainToInstance } = require("class-transformer");
const { validateSync } = require("class-validator");
require("reflect-metadata");

require.extensions[".ts"] = (module, filename) => {
  const output = ts.transpileModule(fs.readFileSync(filename, "utf8"), { compilerOptions: {
    target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS,
    experimentalDecorators: true, emitDecoratorMetadata: true,
  } });
  module._compile(output.outputText, filename);
};
const { ConversationService, CreateConversationDto, CreateConversationKeyEpochDto } = require("../src/conversations.ts");
const { GroupAdditionService, PrepareGroupAdditionDto } = require("../src/group-additions.ts");
const { envelope, additionEnvelope, unwrap, packet, verifyMessage } = require("./seed-john-e2ee-demo.cjs");

function databaseConfig() {
  const override = process.env.CHATAPP_SEED_TEST_DATABASE_URL;
  if (override) {
    const url = new URL(override);
    if (!["localhost", "127.0.0.1", "[::1]"].includes(url.hostname) || Number(url.port || 5432) === 5434
        || !/^\/chatapp_seed_test_[0-9a-f]{16}$/.test(url.pathname)) throw Error("Invalid isolated test database.");
    return { connectionString: url.toString(), connectionTimeoutMillis: 5000 };
  }
  const env = dotenv.parse(fs.readFileSync(path.join(__dirname, "../.env")));
  const url = new URL((env.CHATAPP_DB_URL || "jdbc:postgresql://localhost:5434/chatapp").replace(/^jdbc:/, ""));
  if (!["localhost", "127.0.0.1", "[::1]"].includes(url.hostname) || Number(url.port || 5432) !== 5434
      || url.pathname !== "/chatapp" || (env.CHATAPP_PROFILE && env.CHATAPP_PROFILE !== "local")) {
    throw Error("This test requires the local database.");
  }
  url.username ||= env.CHATAPP_DB_USERNAME || env.POSTGRES_USER;
  url.password ||= env.CHATAPP_DB_PASSWORD || env.POSTGRES_PASSWORD;
  return { connectionString: url.toString(), connectionTimeoutMillis: 5000 };
}

function person() {
  const agreement = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  return { userId: crypto.randomUUID(), deviceId: crypto.randomUUID(),
    agreementKey: agreement.privateKey.export({ type: "pkcs8", format: "pem" }),
    agreementPublicKey: agreement.publicKey.export({ type: "spki", format: "der" }).toString("base64url") };
}
const actor = person => ({ userId: person.userId, deviceId: person.deviceId });
const hasFieldError = (type, value, field) => validateSync(plainToInstance(type, value)).some(error => error.property === field);
const rejected = code => error => error && error.code === code;

test("DTOs accept the 100-member boundary and reject requests above it", () => {
  const ids = Array.from({ length: 100 }, () => crypto.randomUUID());
  const group = members => ({ type: "GROUP", title: "Boundary", memberUserIds: members });
  assert.equal(hasFieldError(CreateConversationDto, group(ids.slice(0, 99)), "memberUserIds"), false);
  assert.equal(hasFieldError(CreateConversationDto, group(ids), "memberUserIds"), true);
  const add = members => ({ operationId: crypto.randomUUID(), memberUserIds: members });
  assert.equal(hasFieldError(PrepareGroupAdditionDto, add(ids.slice(0, 99)), "memberUserIds"), false);
  assert.equal(hasFieldError(PrepareGroupAdditionDto, add(ids), "memberUserIds"), true);
  const item = id => ({ recipientDeviceId: id, ephemeralPublicKey: "AQ", hkdfSalt: "AQ", nonce: "AQ", encryptedContentKey: "AQ" });
  const epoch = members => ({ membershipVersion: 1, epochId: crypto.randomUUID(), recipientEnvelopes: members.map(item) });
  assert.equal(hasFieldError(CreateConversationKeyEpochDto, epoch(ids), "recipientEnvelopes"), false);
  assert.equal(hasFieldError(CreateConversationKeyEpochDto, epoch([...ids, crypto.randomUUID()]), "recipientEnvelopes"), true);
});

test("100-member groups create, distribute keys, add as a non-owner, and serialize competing additions", async () => {
  const config = databaseConfig();
  const pool = new Pool({ ...config, max: 6 });
  const admin = await pool.connect();
  const schema = `chatapp_group_limit_${crypto.randomBytes(8).toString("hex")}`;
  assert.match(schema, /^chatapp_group_limit_[0-9a-f]{16}$/);
  const people = Array.from({ length: 102 }, person);
  const [owner, member] = people;
  let created = false;
  const inScope = async (work, transaction) => {
    const client = await pool.connect();
    try {
      await client.query("BEGIN");
      await client.query(`SET LOCAL search_path TO "${schema}"`);
      const result = await work(client);
      await client.query("COMMIT");
      return result;
    } catch (error) {
      await client.query("ROLLBACK");
      throw error;
    } finally { client.release(); }
  };
  const db = { query: (sql, values) => inScope(client => client.query(sql, values), false),
    tx: work => inScope(work, true) };
  const realtime = { publishGroupMembersChanged: () => {}, publishMessage: () => {} };
  const chats = new ConversationService(db, realtime, { enqueueNewMessage: async () => {} });
  const additions = new GroupAdditionService(db, realtime);
  const roots = [];
  const makeEpoch = async (conversationId, sender, members) => {
    const root = crypto.randomBytes(32), epoch = crypto.randomUUID();
    roots.push(root);
    const wrapped = members.map(recipient => envelope(root, conversationId, epoch, sender.deviceId, 1, recipient));
    await chats.createKeyEpoch(actor(sender), conversationId, { membershipVersion: 1, epochId: epoch, recipientEnvelopes: wrapped });
    return { root, epoch };
  };
  try {
    await admin.query(`CREATE SCHEMA "${schema}"`);
    created = true;
    await admin.query(`SET search_path TO "${schema}"`);
    assert.equal((await admin.query("SELECT current_schema() AS name")).rows[0].name, schema);
    for (const migration of ["V1__initial_schema.sql", "V2__verified_email_and_phone_login.sql",
      "V4__profile_metadata_avatar_and_multi_device.sql", "V7__conversation_key_epochs_and_device_approval.sql",
      "V17__group_avatar_catalog.sql", "V21__group_member_addition_staging.sql"]) {
      await admin.query(fs.readFileSync(path.join(__dirname, "../src/main/resources/db/migration", migration), "utf8"));
    }
    for (const [index, user] of people.entries()) {
      await admin.query("INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status) VALUES($1,$2,$3,$4,'fixture','ACTIVE')",
        [user.userId, `limit-${index}@example.invalid`, `limit_${index}`, `User ${index}`]);
      const key = Buffer.from(user.agreementPublicKey, "base64url");
      await admin.query("INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature,fingerprint,key_version,device_status) VALUES($1,$2,'fixture',$3,$3,$3,$4,1,'ACTIVE')",
        [user.deviceId, user.userId, key, `fingerprint-${index}`]);
    }
    for (const [source, recipients] of [[owner, people.slice(1)], [member, people.slice(2)]]) {
      for (const target of recipients) await admin.query(
        "INSERT INTO friendships(id,user_low_id,user_high_id,requested_by_user_id,friendship_status) VALUES($1,LEAST($2::uuid,$3::uuid),GREATEST($2::uuid,$3::uuid),$2,'ACCEPTED')",
        [crypto.randomUUID(), source.userId, target.userId]);
    }

    await assert.rejects(chats.create(actor(owner), { type: "GROUP", title: "Too many", memberUserIds: people.slice(1, 101).map(user => user.userId) }), rejected("GROUP_MEMBER_LIMIT_EXCEEDED"));
    const createdGroup = await chats.create(actor(owner), { type: "GROUP", title: "One hundred", memberUserIds: people.slice(1, 100).map(user => user.userId) });
    assert.equal(createdGroup.members.length, 100);
    const fullEpoch = await makeEpoch(createdGroup.id, owner, people.slice(0, 100));
    for (const user of people.slice(0, 100)) assert.deepEqual(unwrap(user, createdGroup.id, 1,
      await chats.keyEnvelope(actor(user), createdGroup.id, 1)), fullEpoch.root);
    await assert.rejects(additions.prepare(actor(member), createdGroup.id,
      { operationId: crypto.randomUUID(), memberUserIds: [people[100].userId] }), rejected("GROUP_MEMBER_LIMIT_EXCEEDED"));

    const expanding = await chats.create(actor(owner), { type: "GROUP", title: "Ten to hundred", memberUserIds: people.slice(1, 10).map(user => user.userId) });
    const groupEpoch = await makeEpoch(expanding.id, owner, people.slice(0, 10));
    const oldMessage = await chats.send(actor(member), expanding.id,
      packet(groupEpoch.root, expanding.id, member.deviceId, 1, crypto.randomUUID(), "TEXT", "Tin trước khi thêm", 2));
    const newMembers = people.slice(10, 100);
    const operationId = crypto.randomUUID();
    const plan = await additions.prepare(actor(member), expanding.id,
      { operationId, memberUserIds: newMembers.map(user => user.userId) });
    assert.equal(plan.devices.length, 90);
    const staged = newMembers.map(recipient => ({ kind: "EPOCH", itemId: groupEpoch.epoch,
      ...additionEnvelope(groupEpoch.root, expanding.id, groupEpoch.epoch, member, 1, recipient) }));
    await additions.stage(actor(member), expanding.id, operationId, { envelopes: staged.slice(0, 89) });
    await assert.rejects(additions.commit(actor(member), expanding.id, operationId), rejected("GROUP_HISTORY_KEYS_INCOMPLETE"));
    assert.equal((await chats.recipientDevices(actor(owner), expanding.id)).length, 10);
    await additions.stage(actor(member), expanding.id, operationId, { envelopes: staged.slice(89) });
    await additions.commit(actor(member), expanding.id, operationId);
    assert.equal((await chats.recipientDevices(actor(owner), expanding.id)).length, 100);
    for (const user of newMembers) {
      const key = unwrap(user, expanding.id, 1, await chats.keyEnvelope(actor(user), expanding.id, 1));
      assert.deepEqual(key, groupEpoch.root);
      assert.equal(verifyMessage(key, expanding.id, oldMessage), "Tin trước khi thêm");
      key.fill(0);
    }
    await assert.rejects(additions.prepare(actor(member), expanding.id,
      { operationId: crypto.randomUUID(), memberUserIds: [people[100].userId] }), rejected("GROUP_MEMBER_LIMIT_EXCEEDED"));
    const after = await chats.send(actor(newMembers[0]), expanding.id,
      packet(groupEpoch.root, expanding.id, newMembers[0].deviceId, 1, crypto.randomUUID(), "TEXT", "Tin sau khi thêm", 2));
    assert.equal(verifyMessage(groupEpoch.root, expanding.id, after), "Tin sau khi thêm");

    const race = await chats.create(actor(owner), { type: "GROUP", title: "Concurrent boundary", memberUserIds: people.slice(1, 99).map(user => user.userId) });
    const raceEpoch = await makeEpoch(race.id, owner, people.slice(0, 99));
    const candidates = people.slice(99, 101);
    const ops = candidates.map(() => crypto.randomUUID());
    for (let index = 0; index < candidates.length; index++) {
      const candidate = candidates[index];
      await additions.prepare(actor(owner), race.id, { operationId: ops[index], memberUserIds: [candidate.userId] });
      await additions.stage(actor(owner), race.id, ops[index], { envelopes: [{ kind: "EPOCH", itemId: raceEpoch.epoch,
        ...additionEnvelope(raceEpoch.root, race.id, raceEpoch.epoch, owner, 1, candidate) }] });
    }
    const outcomes = await Promise.allSettled(ops.map(id => additions.commit(actor(owner), race.id, id)));
    assert.equal(outcomes.filter(item => item.status === "fulfilled").length, 1);
    assert.equal(outcomes.filter(item => item.status === "rejected" && item.reason.code === "GROUP_MEMBER_LIMIT_EXCEEDED").length, 1);
    assert.equal((await chats.recipientDevices(actor(owner), race.id)).length, 100);
  } finally {
    for (const root of roots) root.fill(0);
    await admin.query("SET search_path TO public");
    if (created) {
      assert.match(schema, /^chatapp_group_limit_[0-9a-f]{16}$/);
      await admin.query(`DROP SCHEMA "${schema}" CASCADE`);
    }
    admin.release();
    await pool.end();
  }
});
