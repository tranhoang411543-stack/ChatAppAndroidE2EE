"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const { spawnSync } = require("node:child_process");
const demo = require("./seed-john-e2ee-demo.cjs");

test("requires and normalizes an email before doing any setup", () => {
  assert.equal(demo.normalizeEmail("  USER+demo@Example.COM  "), "user+demo@example.com");
  for (const value of ["", "one@", "two@@example.test", "a b@example.test", "x".repeat(260)]) {
    assert.throws(() => demo.normalizeEmail(value), /Email không hợp lệ/);
  }
  const result = spawnSync(process.execPath, [path.join(__dirname, "seed-john-e2ee-demo.cjs")], {
    input: "invalid-email\n", encoding: "utf8", timeout: 5000,
  });
  assert.equal(result.status, 1);
  assert.match(result.stdout, /Nhập email/);
  assert.match(result.stderr, /Email không hợp lệ/);
  assert.doesNotMatch(result.stdout, /tài khoản mẫu|Gradle|ADB/);
});

test("plans friends, pending requests, strangers, and groups of ten with two-sided histories", () => {
  assert.equal(demo.ACCOUNT_COUNT, 27);
  assert.equal(demo.FRIEND_COUNT, 15);
  assert.equal(demo.REQUEST_COUNT, 5);
  assert.equal(demo.OUTGOING_COUNT, 2);
  assert.equal(demo.GROUPS.length, 3);
  const members = demo.GROUPS.flatMap(group => group.indexes);
  assert.equal(new Set(members).size, 15);
  for (const group of demo.GROUPS) {
    assert.equal(group.indexes.length, 9);
    assert.equal(new Set(group.indexes).size, 9);
    assert.ok(group.indexes.every(index => index >= 1 && index <= demo.FRIEND_COUNT));
    assert.doesNotMatch(group.name, /demo/i);
  }
  assert.equal(demo.PEOPLE.length, demo.ACCOUNT_COUNT);
  for (const [name, gender] of demo.PEOPLE) {
    assert.doesNotMatch(name, /demo/i);
    assert.ok(name.trim().includes(" "));
    assert.ok(["FEMALE", "MALE"].includes(gender));
    assert.match(demo.username(name, "12345678"), /^[a-z0-9_]{3,32}$/);
  }
  assert.equal(demo.SIDE_COUNT * 2, 56);
  for (const conversationId of ["00000000-0000-4000-8000-000000000000", "01000000-0000-4000-8000-000000000000"]) {
    for (const text of [i => demo.demoText(i, 1, conversationId), i => demo.ownText(i, conversationId)]) {
      const messages = Array.from({ length: demo.SIDE_COUNT }, (_, i) => text(i));
      assert.equal(new Set(messages).size, demo.SIDE_COUNT);
      assert.ok(messages.some(message => message.length < 40));
      assert.ok(messages.some(message => message.length > 100));
      assert.ok(messages.every(message => !/^\d+\. /.test(message)));
    }
  }
});

test("creates and resumes a protected local identity with complete synthetic profiles", { skip: process.platform !== "win32" }, async () => {
  const base = path.resolve(os.tmpdir());
  const root = fs.mkdtempSync(path.join(base, "chatapp-seed-vault-test-"));
  assert.equal(path.dirname(root), base);
  const target = { id: crypto.randomUUID(), email: "seed-target@example.invalid" };
  const scope = crypto.createHash("sha256").update(`${target.email}|${target.id}`).digest("hex");
  const dir = path.join(root, scope), file = path.join(dir, "identity-v3.dpapi");
  try {
    const first = await demo.vault(target, true, root);
    const resumed = await demo.vault(target, true, root);
    assert.deepEqual(resumed, first);
    assert.equal(first.peers.length, 27);
    assert.equal(new Set(first.peers.map(peer => peer.handle)).size, 27);
    for (const peer of first.peers) {
      assert.match(peer.email, /@chatapp\.test$/);
      assert.ok(peer.name && peer.birthDate && peer.gender && peer.bio);
      assert.equal(Object.hasOwn(peer, "phone"), false);
      assert.equal(Object.hasOwn(peer, "phone_e164"), false);
    }
    assert.equal(fs.readFileSync(file).includes(Buffer.from(target.email)), false);
  } finally {
    if (fs.existsSync(file)) fs.unlinkSync(file);
    if (fs.existsSync(dir)) fs.rmdirSync(dir);
    if (fs.existsSync(root)) fs.rmdirSync(root);
  }
});

function jpegSize(data) {
  let offset = 2;
  while (offset + 4 < data.length && data[offset] === 0xff) {
    const marker = data[offset + 1];
    const size = data.readUInt16BE(offset + 2);
    if ([0xc0, 0xc1, 0xc2].includes(marker)) {
      return { height: data.readUInt16BE(offset + 5), width: data.readUInt16BE(offset + 7) };
    }
    if (size < 2) break;
    offset += 2 + size;
  }
  throw new Error("JPEG dimensions not found");
}

test("ships 20 distinct square JPEG avatars accepted by the profile size limits", async () => {
  const avatars = await demo.loadAvatarSamples();
  assert.equal(avatars.length, demo.AVATAR_COUNT);
  const hashes = new Set();
  for (const avatar of avatars) {
    assert.ok(avatar.length <= 524288);
    assert.deepEqual(jpegSize(avatar), { width: 320, height: 320 });
    hashes.add(crypto.createHash("sha256").update(avatar).digest("hex"));
  }
  assert.equal(hashes.size, demo.AVATAR_COUNT);
});

test("adds a missing avatar through the authenticated API and preserves an existing one", async () => {
  const samples = await demo.loadAvatarSamples();
  const peer = { index: 7 }, calls = [], missing = Object.assign(new Error("missing"), { status: 404, code: "PROFILE_AVATAR_NOT_FOUND" });
  const request = async (method, uri, token, body, headers) => {
    calls.push({ method, uri, token, body, headers });
    if (method === "GET") throw missing;
    return Buffer.alloc(0);
  };
  assert.equal(await demo.ensureDemoAvatar(peer, "demo-token", samples, request), true);
  assert.deepEqual(calls.map(call => [call.method, call.uri]), [["GET", "/me/avatar"], ["PUT", "/me/avatar"]]);
  assert.equal(calls[1].token, "demo-token");
  assert.equal(calls[1].headers["Content-Type"], "image/jpeg");
  assert.deepEqual(calls[1].body, samples[6]);

  let uploads = 0;
  const existing = async method => { if (method === "PUT") uploads++; return Buffer.from("existing avatar"); };
  assert.equal(await demo.ensureDemoAvatar(peer, "demo-token", samples, existing), false);
  assert.equal(uploads, 0);
  const denied = Object.assign(new Error("denied"), { status: 403, code: "FORBIDDEN" });
  await assert.rejects(demo.ensureDemoAvatar(peer, "demo-token", samples, async () => { throw denied; }), denied);
  const reused = [];
  const addReused = async (method, _uri, _token, body) => { if (method === "GET") throw missing; reused.push(body); };
  assert.equal(await demo.ensureDemoAvatar({ index: 21 }, "demo-token", samples, addReused), true);
  assert.deepEqual(reused[0], samples[0]);
  await assert.rejects(demo.ensureDemoAvatar({ index: 28 }, "demo-token", samples, request), /Không tìm thấy ảnh mẫu/);
});

test("the shared packet format authenticates the sender, key ID, and ciphertext", () => {
  const key = crypto.randomBytes(16), conversation = crypto.randomUUID(), sender = crypto.randomUUID();
  const packet = demo.packet(key, conversation, sender, crypto.randomUUID(), "TEXT", "Nội dung kiểm thử",
    crypto.randomUUID(), crypto.randomBytes(12));
  const wire = { ...packet, senderDeviceId: sender };
  assert.equal(demo.verifyMessage(key, conversation, wire), "Nội dung kiểm thử");
  assert.throws(() => demo.verifyMessage(key, conversation, { ...wire, senderDeviceId: crypto.randomUUID() }));
  assert.throws(() => demo.verifyMessage(key, conversation, { ...wire, keyId: crypto.randomUUID() }));
  const tampered = Buffer.from(packet.ciphertext, "base64url");
  tampered[0] ^= 1;
  assert.throws(() => demo.verifyMessage(key, conversation, { ...wire, ciphertext: tampered.toString("base64url") }));
});

test("Android and Node share the same ECDH and packet test vector", () => {
  const fixture = require("../../android/app/src/androidTest/assets/unified_chat_fixture.json");
  const publicKey = (side) => crypto.createPublicKey({ key: Buffer.from(side.spki, "base64url"), type: "spki", format: "der" });
  const privateKey = (side) => ({ key: Buffer.from(side.pkcs8, "base64url"), type: "pkcs8", format: "der" });
  const salt = Buffer.from(fixture.salt, "base64url");
  const keyA = demo.directKey(privateKey(fixture.a), fixture.aId, fixture.bId,
    publicKey(fixture.b), fixture.conversation, fixture.keyId, salt);
  const keyB = demo.directKey(privateKey(fixture.b), fixture.bId, fixture.aId,
    publicKey(fixture.a), fixture.conversation, fixture.keyId, salt);
  assert.deepEqual(keyA, keyB);
  assert.equal(keyA.toString("base64url"), fixture.key);
  assert.equal(demo.verifyMessage(keyB, fixture.conversation, { ...fixture.text, senderDeviceId: fixture.deviceId }),
    fixture.plainText);
  for (const [index, chunk] of fixture.chunks.entries()) {
    const wire = Buffer.from(chunk.wire, "base64url");
    const context = demo.chunkAad(fixture.conversation, fixture.keyId,
      fixture.deviceId, fixture.attachmentId, index);
    assert.equal(demo.decrypt(keyB, wire.subarray(0, 12), context, wire.subarray(12)).toString("base64url"), chunk.plain);
  }
});

const generateEcPrivate = () => crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" })
  .privateKey.export({ type: "pkcs8", format: "pem" });

test("each group member unwraps the same key using only its own device key", () => {
  const key = crypto.randomBytes(16), conversation = crypto.randomUUID(), keyId = crypto.randomUUID();
  const sender = { id: crypto.randomUUID(), deviceId: crypto.randomUUID(),
    agreementKey: generateEcPrivate(), signingKey: generateEcPrivate() };
  const recipients = Array.from({ length: 5 }, () => ({
    id: crypto.randomUUID(), deviceId: crypto.randomUUID(), agreementKey: generateEcPrivate(), signingKey: generateEcPrivate(),
  }));
  const senderDevice = demo.wireDevice(sender);
  for (const recipient of recipients) {
    const recipientEnvelope = demo.envelope(key, conversation, keyId, sender, demo.wireDevice(recipient));
    const stored = { keyId, senderDevice, recipientEnvelope };
    assert.deepEqual(demo.unwrap(recipient, conversation, stored), key);
    const other = recipients.find(item => item.deviceId !== recipient.deviceId);
    assert.throws(() => demo.unwrap(other, conversation, stored));
    assert.throws(() => demo.unwrap(recipient, crypto.randomUUID(), stored));
  }
});

test("invites the selected account into an existing encrypted group in one commit with only the added device", async () => {
  const sender = { id: crypto.randomUUID(), deviceId: crypto.randomUUID(),
    agreementKey: generateEcPrivate(), signingKey: generateEcPrivate() };
  const target = { id: crypto.randomUUID(), deviceId: crypto.randomUUID(),
    agreementKey: generateEcPrivate(), signingKey: generateEcPrivate() };
  const remote = demo.wireDevice(target);
  const keyId = crypto.randomUUID(), root = crypto.randomBytes(16);
  const conv = { id: crypto.randomUUID(), keyId, root, peers: [sender], targetPresent: false };
  const calls = [];
  let committed;
  const request = async (method, uri, token, body) => {
    calls.push({ method, uri, token, body });
    if (uri.endsWith("/member-additions")) return { operationId: body.operationId, keyId, completed: false, devices: [remote] };
    if (uri.endsWith("/commit")) { committed = body; return; }
    throw Error("Unexpected request");
  };
  await demo.addTargetToGroup(conv, { run: "sample" }, target, "synthetic-token", request);
  assert.equal(conv.targetPresent, true);
  assert.equal(committed.recipientEnvelopes.length, 1);
  assert.equal(committed.keyId, keyId);
  assert.deepEqual(demo.unwrap(target, conv.id, { keyId, senderDevice: demo.wireDevice(sender), recipientEnvelope: committed.recipientEnvelopes[0] }), root);
  assert.ok(calls.at(-1).uri.endsWith("/commit"));
  const before = calls.length;
  await demo.addTargetToGroup(conv, { run: "sample" }, target, "synthetic-token", request);
  assert.equal(calls.length, before);
});

test("resume accepts only expected participants and rejects duplicate or unrelated messages", () => {
  const target = { id: crypto.randomUUID() }, state = { run: "test-run" };
  const peers = Array.from({ length: 3 }, (_, i) => ({ id: crypto.randomUUID(), deviceId: crypto.randomUUID(), index: i + 1 }));
  for (const type of ["DIRECT", "GROUP"]) {
    const conv = { id: crypto.randomUUID(), root: crypto.randomBytes(16), keyId: crypto.randomUUID(), type, peers: type === "DIRECT" ? [peers[0]] : peers };
    const index = 3, peer = conv.peers[index % conv.peers.length];
    const id = demo.stableUuid(`${state.run}|message|${conv.id}|${index}`);
    const peerPacket = demo.packet(conv.root, conv.id, peer.deviceId, id, "TEXT", demo.demoText(index, peer.index, conv.id), conv.keyId, crypto.randomBytes(12));
    const sent = { ...peerPacket, senderUserId: peer.id, senderDeviceId: peer.deviceId, attachmentIds: [] };
    const targetDevice = crypto.randomUUID();
    const ownPacket = demo.packet(conv.root, conv.id, targetDevice, crypto.randomUUID(), "TEXT", demo.ownText(0, conv.id), conv.keyId, crypto.randomBytes(12));
    const reply = { ...ownPacket, senderUserId: target.id, senderDeviceId: targetDevice, attachmentIds: [] };
    const result = demo.inspectHistory(conv, state, target, [sent, reply]);
    assert.equal(result.knownPeers.size, 1);
    assert.equal(result.knownOwn.size, 1);
    assert.throws(() => demo.inspectHistory(conv, state, target, [sent, sent]), /không khớp/);
    assert.throws(() => demo.inspectHistory(conv, state, target, [{ ...sent, senderUserId: crypto.randomUUID() }]), /không khớp/);
    assert.throws(() => demo.inspectHistory(conv, state, target, [reply, reply]), /tin trùng/);
    const attachmentPeer = conv.peers[1 % conv.peers.length];
    const attachmentId = crypto.randomUUID();
    const attachmentMessageId = demo.stableUuid(`${state.run}|message|${conv.id}|1`);
    const metadata = JSON.stringify({ kind: "attachment", files: [{ attachmentId }] });
    const attachmentPacket = demo.packet(conv.root, conv.id, attachmentPeer.deviceId, attachmentMessageId, "ATTACHMENT", metadata, conv.keyId, crypto.randomBytes(12), attachmentId);
    const attachmentMessage = { ...attachmentPacket, senderUserId: attachmentPeer.id, senderDeviceId: attachmentPeer.deviceId, attachmentIds: [attachmentId] };
    assert.equal(demo.inspectHistory(conv, state, target, [attachmentMessage]).knownPeers.size, 1);
    assert.throws(() => demo.inspectHistory(conv, state, target, [{ ...attachmentMessage, attachmentIds: [crypto.randomUUID()] }]));
    const ownId = crypto.randomUUID();
    const ownMetadata = JSON.stringify({ kind: "attachment", files: [{ attachmentId: ownId, mimeType: "image/jpeg" }] });
    const ownFilePacket = demo.packet(conv.root, conv.id, targetDevice, crypto.randomUUID(), "ATTACHMENT", ownMetadata, conv.keyId, crypto.randomBytes(12), ownId);
    const ownFile = { ...ownFilePacket, senderUserId: target.id, senderDeviceId: targetDevice, attachmentIds: [ownId] };
    assert.deepEqual([...demo.inspectHistory(conv, state, target, [ownFile]).knownOwn], [1]);
    assert.throws(() => demo.inspectHistory(conv, state, target, [{ ...ownFile, attachmentIds: [crypto.randomUUID()] }]));
  }
});

test("resumes alternating two-sided direct and group histories without duplicating messages", async () => {
  const state = { run: "history-fixture" }, target = { id: crypto.randomUUID() }, targetDevice = crypto.randomUUID();
  for (const type of ["DIRECT", "GROUP"]) {
    const peers = Array.from({ length: type === "GROUP" ? 9 : 1 }, (_, index) => ({
      id: crypto.randomUUID(), deviceId: crypto.randomUUID(), index: index + 1,
      secretSeed: crypto.randomBytes(32).toString("base64url"),
    }));
    const root = crypto.randomBytes(16);
    const conv = { id: crypto.randomUUID(), keyId: crypto.randomUUID(), type, root, peers,
      peerRoots: new Map(peers.map(peer => [peer.id, root])) };
    const tokens = new Map(peers.map(peer => [peer.id, peer.id]));
    const messages = [], files = new Map();
    const request = async (method, uri, token, body) => {
      if (method === "GET" && uri.includes("/messages?")) return [...messages];
      if (method === "POST" && uri.endsWith("/nonces")) return { reservationId: crypto.randomUUID() };
      if (method === "POST" && uri.endsWith("/attachments")) { files.set(body.attachmentId, { ...body }); return; }
      if (method === "PUT" && uri.includes("/chunks/")) {
        const id = uri.split("/")[2];
        files.get(id).wire = Buffer.from(body);
        return;
      }
      if (method === "POST" && uri.endsWith("/finalize")) return;
      if (method === "POST" && uri.endsWith("/messages")) {
        const sender = peers.find(peer => peer.id === token);
        assert.ok(sender);
        const message = { ...body, senderUserId: sender.id, senderDeviceId: sender.deviceId };
        demo.verifyMessage(root, conv.id, message);
        messages.push(message);
        return;
      }
      throw Error(`Unexpected fixture request ${method} ${uri}`);
    };
    const originalLog = console.log;
    console.log = () => {};
    try {
      for (let count = 2; count <= demo.SIDE_COUNT; count += 2) {
        await demo.history([conv], state, target, tokens, count, request);
        for (let index = count - 2; index < count; index++) {
          const attachment = index === 1 || index === 2;
          const id = attachment ? crypto.randomUUID() : null;
          const body = attachment ? JSON.stringify({ kind: "attachment", files: [{ attachmentId: id, mimeType: index === 1 ? "image/jpeg" : "text/plain" }] })
            : demo.ownText(index, conv.id);
          const message = demo.packet(root, conv.id, targetDevice, crypto.randomUUID(), attachment ? "ATTACHMENT" : "TEXT", body, conv.keyId, crypto.randomBytes(12), id);
          messages.push({ ...message, senderUserId: target.id, senderDeviceId: targetDevice, attachmentIds: id ? [id] : [] });
        }
      }
      assert.equal(messages.length, 56);
      assert.equal(messages.filter(message => message.senderUserId === target.id).length, 28);
      assert.equal(messages.filter(message => message.packetKind === "ATTACHMENT").length, 4);
      assert.equal(files.size, 2);
      for (const file of files.values()) {
        assert.ok(Buffer.isBuffer(file.wire));
        assert.equal(crypto.createHash("sha256").update(file.wire).digest("base64url"), file.ciphertextSha256);
      }
      await demo.history([conv], state, target, tokens, demo.SIDE_COUNT, request);
      assert.equal(messages.length, 56);
      const extra = demo.packet(root, conv.id, targetDevice, crypto.randomUUID(), "TEXT", "Tin ngoài kế hoạch", conv.keyId, crypto.randomBytes(12));
      messages.push({ ...extra, senderUserId: target.id, senderDeviceId: targetDevice, attachmentIds: [] });
      await assert.rejects(demo.history([conv], state, target, tokens, demo.SIDE_COUNT, request), /không thuộc lần chạy/);
    } finally { console.log = originalLog; root.fill(0); }
  }
});
