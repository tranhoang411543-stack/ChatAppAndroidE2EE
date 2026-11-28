"use strict";

// Local-only fixtures. Demo credentials/private keys are protected by Windows DPAPI.
// The selected user's messages and accepted friendships use their Android session.
// Existing data is not deleted, and the selected account's keys are not replaced.
const crypto = require("node:crypto");
const fs = require("node:fs/promises");
const path = require("node:path");
const { spawn, spawnSync } = require("node:child_process");
const readline = require("node:readline/promises");
const zlib = require("node:zlib");
const argon2 = require("argon2");
const dotenv = require("dotenv");
const { Pool } = require("pg");

const BACKEND = path.resolve(__dirname, "..");
const ANDROID = path.resolve(BACKEND, "..", "android");
const VAULT_ROOT = path.join(BACKEND, "storage", "local-e2ee-demo-v3");
const AVATAR_DIR = path.join(__dirname, "demo-avatars");
const TEST_ASSET_DIR = path.join(ANDROID, "app", "src", "androidTest", "assets");
const DIALOGUES = require(path.join(TEST_ASSET_DIR, "demo_seed_dialogues.json"));
const API = "http://127.0.0.1:8080/v1";
const SIDE_COUNT = 28;
const FRIEND_COUNT = 15;
const REQUEST_COUNT = 5;
const OUTGOING_COUNT = 2;
const ACCOUNT_COUNT = 27;
const AVATAR_COUNT = 20;
const GROUPS = [
  { name: "Hội cuối tuần", indexes: [1, 2, 3, 4, 5, 6, 7, 8, 9] },
  { name: "Bạn bè đại học", indexes: [6, 1, 2, 7, 8, 10, 11, 12, 13] },
  { name: "Góc chia sẻ", indexes: [11, 3, 4, 5, 12, 13, 14, 15, 1] },
];
const PEOPLE = [
  ["Nguyễn Minh Anh", "FEMALE"], ["Trần Gia Huy", "MALE"], ["Lê Phương Linh", "FEMALE"],
  ["Phạm Tuấn Kiệt", "MALE"], ["Võ Bảo Ngọc", "FEMALE"], ["Đặng Đức Anh", "MALE"],
  ["Bùi Thảo Vy", "FEMALE"], ["Ngô Quốc Bảo", "MALE"], ["Đỗ Hà My", "FEMALE"],
  ["Hoàng Thanh Tùng", "MALE"], ["Dương Khánh An", "FEMALE"], ["Phan Mai Chi", "FEMALE"],
  ["Trịnh Nhật Nam", "MALE"], ["Nguyễn Ngọc Hân", "FEMALE"], ["Trần Minh Khang", "MALE"],
  ["Lê Quỳnh Anh", "FEMALE"], ["Vũ Hoàng Long", "MALE"], ["Hồ Bảo Trân", "FEMALE"],
  ["Đinh Anh Thư", "FEMALE"], ["Phạm Đức Minh", "MALE"], ["Nguyễn Hải Yến", "FEMALE"],
  ["Trần Gia Bảo", "MALE"], ["Lê Thu Hà", "FEMALE"], ["Bùi Quang Vinh", "MALE"],
  ["Đỗ Ngọc Mai", "FEMALE"], ["Phạm Ngọc Ánh", "FEMALE"], ["Vũ Quốc Khánh", "MALE"],
];
const BIOS = ["Thích những cuộc gặp gỡ và câu chuyện giản dị.", "Yêu âm nhạc, cà phê và những chuyến đi ngắn.",
  "Mỗi ngày học thêm một điều mới.", "Thích đọc sách và dành thời gian cho gia đình.", "Rất vui được làm quen với mọi người."];
function dialogueFor(conversationId = "00000000-0000-4000-8000-000000000000") {
  return DIALOGUES[parseInt(conversationId.slice(0, 2), 16) % DIALOGUES.length];
}
function demoText(index, _participant, conversationId) { return dialogueFor(conversationId).peer[index]; }
function ownText(index, conversationId) { return dialogueFor(conversationId).own[index]; }
function isAttachmentIndex(index) { return index === 1 || index === 2; }
function ownAttachmentId(conversationId, index) { return stableUuid(`chatapp-demo-v3|own-attachment|${conversationId}|${index}`); }
function username(name, run) {
  const stem = name.normalize("NFD").replace(/[\u0300-\u036f]/g, "").replace(/đ/gi, "d")
    .toLowerCase().replace(/[^a-z0-9]+/g, "_").replace(/^_|_$/g, "").slice(0, 23);
  return `${stem}_${run.slice(0, 6)}`;
}

function b64(b) { return Buffer.from(b).toString("base64url"); }
function un64(s) { return Buffer.from(s, "base64url"); }
function hash(data) { return crypto.createHash("sha256").update(data).digest(); }
function hkdf(ikm, salt, info, length) { return Buffer.from(crypto.hkdfSync("sha256", ikm, salt, Buffer.from(info), length)); }
function bytesUuid(value) { return Buffer.from(value.replaceAll("-", ""), "hex"); }
function stableUuid(seed) {
  const b = hash(Buffer.from(seed)).subarray(0, 16);
  b[6] = (b[6] & 15) | 64; b[8] = (b[8] & 63) | 128;
  const h = b.toString("hex");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}
function encrypt(key, nonce, aad, bytes) {
  const c = crypto.createCipheriv("aes-128-gcm", key, nonce);
  c.setAAD(Buffer.from(aad));
  return Buffer.concat([c.update(bytes), c.final(), c.getAuthTag()]);
}
function decrypt(key, nonce, aad, bytes) {
  const d = crypto.createDecipheriv("aes-128-gcm", key, nonce);
  d.setAAD(Buffer.from(aad)); d.setAuthTag(bytes.subarray(bytes.length - 16));
  return Buffer.concat([d.update(bytes.subarray(0, -16)), d.final()]);
}
function publicBytes(privatePem) {
  return crypto.createPublicKey(privatePem).export({ type: "spki", format: "der" });
}
function makeKey() {
  return crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" }).privateKey.export({ type: "pkcs8", format: "pem" });
}
function peerPassword(peer) {
  // The first version of this local seed stored a generated password in its DPAPI vault.
  if (typeof peer.password === "string" && !peer.secretSeed) return peer.password;
  return b64(crypto.createHmac("sha256", un64(peer.secretSeed)).update(`chatapp-demo-login-v2|${peer.id}`).digest());
}
function attachmentNonce(peer, id, bytes) {
  return crypto.createHmac("sha256", un64(peer.secretSeed))
    .update(`chatapp-demo-attachment-nonce-v2|${id}|`)
    .update(hash(bytes)).digest().subarray(0, 12);
}
function sign(privatePem, bytes) { return crypto.sign("sha256", bytes, privatePem); }
function int32(v) { const b = Buffer.alloc(4); b.writeInt32BE(v); return b; }
function deviceBundle(peer) {
  const agreement = publicBytes(peer.agreementKey);
  const signing = publicBytes(peer.signingKey);
  const payload = Buffer.concat([Buffer.from(`chatapp-v1|device-bundle|${peer.deviceId}|1|`), int32(agreement.length), agreement, int32(signing.length), signing]);
  return { agreement, signing, signature: sign(peer.signingKey, payload), fingerprint: b64(hash(Buffer.concat([agreement, signing]))) };
}
function verifyDevice(remote) {
  const agreement = un64(remote.agreementPublicKey), signing = un64(remote.signingPublicKey);
  const publicKey = crypto.createPublicKey({ key: signing, type: "spki", format: "der" });
  const agreementKey = crypto.createPublicKey({ key: agreement, type: "spki", format: "der" });
  if (publicKey.asymmetricKeyDetails?.namedCurve !== "prime256v1" || agreementKey.asymmetricKeyDetails?.namedCurve !== "prime256v1") throw Error("Device key curve mismatch.");
  const payload = Buffer.concat([Buffer.from(`chatapp-v1|device-bundle|${remote.deviceId}|${remote.keyVersion}|`), int32(agreement.length), agreement, int32(signing.length), signing]);
  if (b64(hash(Buffer.concat([agreement, signing]))) !== remote.fingerprint || !crypto.verify("sha256", payload, publicKey, un64(remote.publicKeySignature))) throw Error("Device bundle verification failed.");
}
function verifyAccount(remote) {
  verifyDevice(remote); verifyDevice(remote.accountKeySignerDevice);
  const signer = remote.accountKeySignerDevice;
  if (remote.userId !== signer.userId || remote.accountKeySignerDeviceId !== signer.deviceId || remote.accountKeySigningPublicKey !== signer.signingPublicKey) throw Error("Account signer mismatch.");
  const accountPublic = crypto.createPublicKey({ key: un64(remote.accountPublicKey), type: "spki", format: "der" });
  const signerKey = crypto.createPublicKey({ key: un64(signer.signingPublicKey), type: "spki", format: "der" });
  const payload = Buffer.from(`chatapp-v1|account-ecdh|${remote.userId}|${remote.accountKeyVersion}|${remote.accountPublicKey}`);
  if (accountPublic.asymmetricKeyDetails?.namedCurve !== "prime256v1" || !crypto.verify("sha256", payload, signerKey, un64(remote.accountKeySignature))) throw Error("Account key signature verification failed.");
  return accountPublic;
}
function pairKey(privateKey, accountPublic, ownId, otherId) {
  const scope = [ownId, otherId].sort().join("|");
  const shared = crypto.diffieHellman({ privateKey: crypto.createPrivateKey(privateKey), publicKey: accountPublic });
  try { return hkdf(shared, hash(Buffer.from(`chatapp-v4-account|friendship-salt|${scope}`)), `chatapp-v4-account|friendship-key|${scope}`, 32); }
  finally { shared.fill(0); }
}
function directKey(pair, conversationId, version, a, b) {
  const context = `${conversationId}|${version}|${[a, b].sort().join("|")}`;
  return hkdf(pair, hash(Buffer.from(`chatapp-v3|direct-conversation-salt|${context}`)), `chatapp-v3|direct-conversation-key|${context}`, 32);
}
function envelope(root, conversationId, epochId, senderId, version, recipient) {
  const ephemeral = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const shared = crypto.diffieHellman({ privateKey: ephemeral.privateKey, publicKey: crypto.createPublicKey({ key: un64(recipient.agreementPublicKey), type: "spki", format: "der" }) });
  const salt = crypto.randomBytes(32), nonce = crypto.randomBytes(12);
  const context = `${conversationId}|${epochId}|${senderId}|${version}|${recipient.deviceId}`;
  const key = hkdf(shared, salt, `chatapp-v1|conversation-key|${context}`, 16);
  const ciphertext = encrypt(key, nonce, `chatapp-v1|conversation-envelope|${context}`, root);
  shared.fill(0); key.fill(0);
  return { recipientDeviceId: recipient.deviceId, ephemeralPublicKey: b64(ephemeral.publicKey.export({ type: "spki", format: "der" })), hkdfSalt: b64(salt), nonce: b64(nonce), encryptedContentKey: b64(ciphertext) };
}
function additionEnvelope(root, conversationId, epochId, sender, version, recipient) {
  const shared = crypto.diffieHellman({ privateKey: crypto.createPrivateKey(sender.agreementKey),
    publicKey: crypto.createPublicKey({ key: un64(recipient.agreementPublicKey), type: "spki", format: "der" }) });
  const salt = crypto.randomBytes(32), nonce = crypto.randomBytes(12);
  const context = `${conversationId}|${epochId}|${sender.deviceId}|${version}|${recipient.deviceId}`;
  const key = hkdf(shared, salt, `chatapp-v1|conversation-key|${context}`, 16);
  try {
    return { recipientDeviceId: recipient.deviceId, ephemeralPublicKey: b64(publicBytes(sender.agreementKey)),
      hkdfSalt: b64(salt), nonce: b64(nonce),
      encryptedContentKey: b64(encrypt(key, nonce, `chatapp-v1|conversation-envelope|${context}`, root)) };
  } finally { shared.fill(0); key.fill(0); }
}
function unwrap(peer, conversationId, version, packet) {
  const item = packet.recipientEnvelope;
  const context = `${conversationId}|${packet.epochId}|${packet.senderDeviceId}|${version}|${peer.deviceId}`;
  const shared = crypto.diffieHellman({ privateKey: crypto.createPrivateKey(peer.agreementKey), publicKey: crypto.createPublicKey({ key: un64(item.ephemeralPublicKey), type: "spki", format: "der" }) });
  const key = hkdf(shared, un64(item.hkdfSalt), `chatapp-v1|conversation-key|${context}`, 16);
  try { return decrypt(key, un64(item.nonce), `chatapp-v1|conversation-envelope|${context}`, un64(item.encryptedContentKey)); }
  finally { shared.fill(0); key.fill(0); }
}
function packet(root, conversationId, sender, version, id, kind, plaintext, protocolVersion = 3) {
  if (![2, 3].includes(protocolVersion)) throw Error("Unsupported demo message protocol.");
  const info = protocolVersion === 3
    ? `chatapp-v3|direct-message-key|${conversationId}|${version}|${kind}|${id}`
    : `chatapp-v2|message-key|${conversationId}|${version}|${kind}|${id}`;
  const aad = protocolVersion === 3
    ? `chatapp-v3|direct-message|${conversationId}|${sender}|${id}|${version}|${kind}`
    : `chatapp-v2|message|${conversationId}|${sender}|${id}|${version}|${kind}`;
  const key = hkdf(root, bytesUuid(id), info, 16), nonce = crypto.randomBytes(12);
  const input = Buffer.from(plaintext);
  const ciphertext = encrypt(key, nonce, aad, input);
  if (!decrypt(key, nonce, aad, ciphertext).equals(input)) throw Error("Message encryption check failed.");
  key.fill(0);
  return { clientMessageId: id, membershipVersion: version, protocolVersion, packetKind: kind, nonce: b64(nonce), ciphertext: b64(ciphertext), recipientEnvelopes: [] };
}
function verifyMessage(root, conversationId, message) {
  if (![2, 3].includes(message.protocolVersion)) throw Error("Unexpected message protocol in a demo conversation.");
  const { senderDeviceId: sender, membershipVersion: version, clientMessageId: id, packetKind: kind } = message;
  const info = message.protocolVersion === 3
    ? `chatapp-v3|direct-message-key|${conversationId}|${version}|${kind}|${id}`
    : `chatapp-v2|message-key|${conversationId}|${version}|${kind}|${id}`;
  const aad = message.protocolVersion === 3
    ? `chatapp-v3|direct-message|${conversationId}|${sender}|${id}|${version}|${kind}`
    : `chatapp-v2|message|${conversationId}|${sender}|${id}|${version}|${kind}`;
  const key = hkdf(root, bytesUuid(id), info, 16);
  try { return decrypt(key, un64(message.nonce), aad, un64(message.ciphertext)).toString("utf8"); }
  finally { key.fill(0); }
}
function crc32(bytes) { let c = 0xffffffff; for (const b of bytes) { c ^= b; for (let i = 0; i < 8; i++) c = (c >>> 1) ^ ((c & 1) ? 0xedb88320 : 0); } return (c ^ 0xffffffff) >>> 0; }
function makePng(seed) {
  const w = 144, h = 96, data = Buffer.alloc(h * (1 + w * 4));
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) { const i = y * (1 + w * 4) + 1 + 4 * x; data[i] = (x * 2 + seed * 31) % 256; data[i + 1] = (y * 2 + seed * 17) % 256; data[i + 2] = (x + y + seed * 19) % 256; data[i + 3] = 255; }
  function chunk(type, bytes) { const body = Buffer.concat([Buffer.from(type), bytes]), n = Buffer.alloc(4), crc = Buffer.alloc(4); n.writeUInt32BE(bytes.length); crc.writeUInt32BE(crc32(body)); return Buffer.concat([n, body, crc]); }
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 6;
  return Buffer.concat([Buffer.from([137,80,78,71,13,10,26,10]), chunk("IHDR", ihdr), chunk("IDAT", zlib.deflateSync(data)), chunk("IEND", Buffer.alloc(0))]);
}
function protect(data, operation) {
  const command = `Add-Type -AssemblyName System.Security; $b=[Convert]::FromBase64String([Console]::In.ReadToEnd()); $r=[System.Security.Cryptography.ProtectedData]::${operation}($b,$null,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); [Console]::Out.Write([Convert]::ToBase64String($r))`;
  const result = spawnSync("powershell.exe", ["-NoProfile", "-NonInteractive", "-Command", command], { input: Buffer.from(data).toString("base64"), encoding: "utf8", maxBuffer: 1024 * 1024, windowsHide: true });
  if (result.status !== 0) throw Error(`Windows credential protection failed (${operation}).`);
  return Buffer.from(result.stdout.trim(), "base64");
}
async function vault(target, create, root = VAULT_ROOT) {
  const scope = hash(Buffer.from(`${target.email}|${target.id}`, "utf8")).toString("hex");
  const file = path.join(root, scope, "identity-v3.dpapi");
  try {
    const state = JSON.parse(protect(await fs.readFile(file), "Unprotect").toString("utf8"));
    if (state.version !== 3 || state.targetEmail !== target.email || state.targetId !== target.id
        || !Array.isArray(state.peers) || state.peers.length !== ACCOUNT_COUNT
        || state.peers.some(peer => typeof peer.secretSeed !== "string" || un64(peer.secretSeed).length !== 32)) {
      throw Error("The encrypted demo identity does not match the selected account.");
    }
    return state;
  }
  catch (error) {
    if (error.code !== "ENOENT") throw error;
    if (!create) {
      const missing = Error("Chưa có bộ dữ liệu mẫu phiên bản mới cho email này; hãy chạy script tạo trước.");
      missing.code = "DEMO_VAULT_NOT_FOUND";
      throw missing;
    }
    const run = crypto.randomBytes(4).toString("hex");
    const peers = PEOPLE.map(([name, gender], i) => ({
      index: i + 1, id: crypto.randomUUID(), deviceId: crypto.randomUUID(),
      email: `${username(name, run)}@chatapp.test`, handle: username(name, run), name, gender,
      birthDate: `${1993 + (i % 11)}-${String(1 + i % 12).padStart(2, "0")}-${String(1 + (i * 7) % 28).padStart(2, "0")}`,
      bio: BIOS[i % BIOS.length], secretSeed: b64(crypto.randomBytes(32)),
      signingKey: makeKey(), agreementKey: makeKey(), accountKey: makeKey(),
    }));
    const data = { version: 3, run, targetEmail: target.email, targetId: target.id, peers };
    await fs.mkdir(path.dirname(file), { recursive: true });
    await fs.writeFile(file, protect(Buffer.from(JSON.stringify(data)), "Protect"), { flag: "wx" });
    return data;
  }
}
async function dbConfig() {
  const env = dotenv.parse(await fs.readFile(path.join(BACKEND, ".env")));
  const raw = env.CHATAPP_DB_URL || "jdbc:postgresql://localhost:5434/chatapp";
  const url = new URL(raw.startsWith("jdbc:") ? raw.slice(5) : raw);
  if (!["localhost", "127.0.0.1", "[::1]"].includes(url.hostname) || Number(url.port || 5432) !== 5434 || url.pathname !== "/chatapp" || env.POSTGRES_DB !== "chatapp" || (env.CHATAPP_PROFILE && env.CHATAPP_PROFILE !== "local")) throw Error("Refusing a non-local database.");
  url.username ||= env.CHATAPP_DB_USERNAME || env.POSTGRES_USER;
  url.password ||= env.CHATAPP_DB_PASSWORD || env.POSTGRES_PASSWORD;
  if (!url.username || !url.password) throw Error("Local database credentials missing.");
  return { connectionString: url.toString(), connectionTimeoutMillis: 5000, application_name: "chatapp_local_e2ee_demo" };
}
async function api(method, uri, token, body, headers = {}) {
  const h = { ...headers };
  if (token) h.Authorization = `Bearer ${token}`;
  if (body && !Buffer.isBuffer(body)) { h["Content-Type"] = "application/json"; body = JSON.stringify(body); }
  const response = await fetch(API + uri, { method, headers: h, body, signal: AbortSignal.timeout(15000) });
  const contentType = response.headers.get("content-type") || "";
  const result = contentType.includes("application/json") ? await response.json() : Buffer.from(await response.arrayBuffer());
  if (!response.ok) { const e = Error(`${method} ${uri.replace(/\?.*/, "")} returned ${response.status} (${result?.code || "unknown"}).`); e.code = result?.code; e.status = response.status; throw e; }
  return result;
}
async function loadAvatarSamples() {
  const images = [];
  for (let index = 1; index <= AVATAR_COUNT; index++) {
    const filename = `avatar-${String(index).padStart(2, "0")}.jpg`;
    let image;
    try { image = await fs.readFile(path.join(AVATAR_DIR, filename)); }
    catch (error) {
      if (error.code === "ENOENT") throw Error(`Thiếu ảnh mẫu ${filename} trong thư mục demo-avatars.`);
      throw error;
    }
    if (image.length < 4 || image.length > 524288 || image[0] !== 0xff || image[1] !== 0xd8
        || image[image.length - 2] !== 0xff || image[image.length - 1] !== 0xd9) {
      throw Error(`Ảnh mẫu ${filename} không phải JPEG hợp lệ hoặc vượt quá 512 KiB.`);
    }
    images.push(image);
  }
  return images;
}
async function ensureDemoAvatar(peer, token, samples, request = api) {
  if (!Number.isInteger(peer.index) || peer.index < 1 || peer.index > ACCOUNT_COUNT
      || !Buffer.isBuffer(samples[(peer.index - 1) % AVATAR_COUNT])) throw Error("Không tìm thấy ảnh mẫu cho tài khoản.");
  try {
    const current = await request("GET", "/me/avatar", token);
    if (!Buffer.isBuffer(current) || current.length === 0) throw Error("Ảnh đại diện hiện có không hợp lệ.");
    return false;
  } catch (error) {
    if (error.status !== 404 || error.code !== "PROFILE_AVATAR_NOT_FOUND") throw error;
  }
  await request("PUT", "/me/avatar", token, samples[(peer.index - 1) % AVATAR_COUNT], { "Content-Type": "image/jpeg" });
  return true;
}
function runAdb(args, options = {}) {
  const result = spawnSync("adb", args, { encoding: "utf8", windowsHide: true, timeout: 30000, ...options });
  if (result.error || result.status !== 0) throw Error("Không thể chạy ADB. Hãy kiểm tra thiết bị và Android SDK.");
  return result.stdout || "";
}
async function selectDevice(prompt) {
  const output = runAdb(["devices"]);
  const devices = output.split(/\r?\n/).slice(1).map(line => line.trim().split(/\s+/))
    .filter(parts => parts.length >= 2 && parts[1] === "device").map(parts => parts[0]);
  if (!devices.length) throw Error("Không có thiết bị Android đã kết nối và cho phép gỡ lỗi USB.");
  if (process.env.ANDROID_SERIAL) {
    if (!devices.includes(process.env.ANDROID_SERIAL)) throw Error("ANDROID_SERIAL không khớp thiết bị đang kết nối.");
    return process.env.ANDROID_SERIAL;
  }
  if (devices.length === 1) return devices[0];
  console.log(`Thiết bị có thể dùng: ${devices.join(", ")}`);
  const serial = (await prompt.question("Nhập serial của thiết bị đã đăng nhập tài khoản: ")).trim();
  if (!devices.includes(serial)) throw Error("Serial không khớp thiết bị đang kết nối.");
  return serial;
}
function prepareInstrumentation(serial) {
  runAdb(["-s", serial, "shell", "run-as", "com.chatapp.android", "true"]);
  console.log("Đang chuẩn bị công cụ kiểm thử Android cho phiên đăng nhập hiện tại...");
  const result = spawnSync(process.env.ComSpec || "cmd.exe", ["/d", "/c", "gradlew.bat", ":app:assembleDebugAndroidTest", "-PchatappDemoSeedInstrumentation=true"],
    { cwd: ANDROID, stdio: "inherit", windowsHide: true });
  if (result.error || result.status !== 0) throw Error("Không thể build công cụ kiểm thử Android; chưa tạo tài khoản mẫu.");
  const apk = path.join(ANDROID, "app", "build", "outputs", "apk", "androidTest", "debug", "app-debug-androidTest.apk");
  runAdb(["-s", serial, "install", "-r", apk], { timeout: 120000 });
}
function instrument(serial, target, mode, ids, count) {
  const args = ["-s", serial, "shell", "am", "instrument", "-w", "-r", "-e", "mode", mode,
    "-e", "userId", target.id, "-e", "email64", b64(Buffer.from(target.email, "utf8"))];
  if (ids) args.push("-e", "ids", ids.join(","));
  if (count) args.push("-e", "count", String(count));
  args.push("com.chatapp.android.test/com.chatapp.android.test.DemoSeedInstrumentation");
  return new Promise((resolve, reject) => {
    const child = spawn("adb", args, { windowsHide: true });
    let output = "", failed = false;
    const timeout = setTimeout(() => { failed = true; child.kill(); reject(Error("Thiết bị xử lý dữ liệu mẫu quá thời gian.")); }, 900000);
    child.stdout.on("data", chunk => {
      const text = chunk.toString("utf8");
      output += text;
      for (const line of text.split(/\r?\n/)) {
        if (line.startsWith("INSTRUMENTATION_STATUS: progress=")) console.log(line.slice("INSTRUMENTATION_STATUS: progress=".length));
      }
      if (output.length > 1024 * 1024) { failed = true; child.kill(); reject(Error("Đầu ra kiểm thử Android vượt giới hạn.")); }
    });
    child.stderr.on("data", () => {});
    child.on("error", () => { if (!failed) { failed = true; clearTimeout(timeout); reject(Error("Không thể kết nối ADB.")); } });
    child.on("close", code => {
      clearTimeout(timeout);
      if (failed) return;
      if (code !== 0 || !output.includes("INSTRUMENTATION_RESULT: status=PASS")) {
        const failure = output.match(/FAIL: ([^\r\n]+)/);
        reject(Error(`Thiết bị Android không hoàn tất bước ${mode}${failure ? `: ${failure[1]}` : "."}`));
      } else resolve();
    });
  });
}
async function targetRow(db, email) {
  const r = await db.query("SELECT id, email, account_status, account_ecdh_public_key IS NOT NULL AS has_key FROM user_accounts WHERE lower(email)=$1", [email]);
  if (r.rowCount !== 1 || r.rows[0].account_status !== "ACTIVE" || !r.rows[0].has_key) throw Error("Không tìm thấy tài khoản đang hoạt động có khóa mã hóa cho email đã nhập.");
  return { ...r.rows[0], email: String(r.rows[0].email).toLowerCase() };
}
async function insertPeer(db, peer) {
  const bundle = deviceBundle(peer);
  const existing = await db.query("SELECT id,email,handle,account_status FROM user_accounts WHERE id=$1 OR email=$2 OR handle=$3", [peer.id, peer.email, peer.handle]);
  if (existing.rowCount) {
    const row = existing.rows[0];
    if (existing.rowCount !== 1 || row.id !== peer.id || row.email !== peer.email || row.handle !== peer.handle || row.account_status !== "ACTIVE") throw Error("Fixture user identity collision; stopped without changes.");
  } else {
    const passwordHash = await argon2.hash(peerPassword(peer), { type: argon2.argon2id, memoryCost: 16384, timeCost: 2, parallelism: 1, hashLength: 32 });
    await db.query("INSERT INTO user_accounts(id,email,handle,display_name,password_hash,account_status,birth_date,gender,bio) " +
      "VALUES($1,$2,$3,$4,$5,'ACTIVE',$6,$7,$8)",
    [peer.id, peer.email, peer.handle, peer.name, passwordHash, peer.birthDate, peer.gender, peer.bio]);
  }
  const devices = await db.query("SELECT user_id,agreement_public_key,signing_public_key,public_key_signature,fingerprint,device_status FROM devices WHERE id=$1", [peer.deviceId]);
  if (devices.rowCount) {
    const d = devices.rows[0];
    if (d.user_id !== peer.id || d.device_status !== "ACTIVE" || !d.agreement_public_key.equals(bundle.agreement) || !d.signing_public_key.equals(bundle.signing) || d.fingerprint !== bundle.fingerprint) throw Error("Fixture device identity collision; stopped without changes.");
  } else {
    await db.query("INSERT INTO devices(id,user_id,label,agreement_public_key,signing_public_key,public_key_signature,fingerprint,key_version,device_status) VALUES($1,$2,$3,$4,$5,$6,$7,1,'ACTIVE')", [peer.deviceId, peer.id, `ChatApp demo ${peer.index}`, bundle.agreement, bundle.signing, bundle.signature, bundle.fingerprint]);
  }
}
async function login(peer) {
  const nonce = crypto.randomBytes(32);
  const signature = sign(peer.signingKey, Buffer.concat([Buffer.from(`chatapp-v1|login-proof|${peer.deviceId}|`), nonce]));
  const response = await api("POST", "/auth/login", null, { identifier: peer.email, password: peerPassword(peer), deviceId: peer.deviceId, deviceProofNonce: b64(nonce), deviceProofSignature: b64(signature) });
  if (response.userId !== peer.id || response.deviceId !== peer.deviceId || !response.accessToken) throw Error("Demo device login failed.");
  return response.accessToken;
}
async function registerAccountKey(peer, token) {
  const pub = b64(publicBytes(peer.accountKey));
  const payload = Buffer.from(`chatapp-v1|account-ecdh|${peer.id}|1|${pub}`);
  await api("POST", "/auth/account-ecdh-key", token, { publicKey: pub, keyVersion: 1, deviceSignature: b64(sign(peer.signingKey, payload)) });
}
async function prepare(pool, state, target, from, to, tokens, avatarSamples) {
  for (let i = from; i <= to; i++) {
    const peer = state.peers[i - 1];
    const client = await pool.connect();
    try { await client.query("BEGIN"); await insertPeer(client, peer); await client.query("COMMIT"); }
    catch (error) { await client.query("ROLLBACK"); throw error; }
    finally { client.release(); }
    const token = await login(peer); tokens.set(peer.id, token); await registerAccountKey(peer, token);
    await ensureDemoAvatar(peer, token, avatarSamples);
    const f = await pool.query("SELECT friendship_status,requested_by_user_id FROM friendships WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)", [peer.id, target.id]);
    if (i <= FRIEND_COUNT + REQUEST_COUNT) {
      if (!f.rowCount) await api("POST", `/friends/requests/${target.id}`, token);
      else if (!(f.rows[0].friendship_status === "ACCEPTED" || (f.rows[0].friendship_status === "PENDING" && f.rows[0].requested_by_user_id === peer.id))) throw Error(`Trạng thái bạn bè của tài khoản mẫu ${i} không phù hợp.`);
    } else if (i <= FRIEND_COUNT + REQUEST_COUNT + OUTGOING_COUNT) {
      if (f.rowCount && (f.rows[0].friendship_status !== "PENDING" || f.rows[0].requested_by_user_id !== target.id)) {
        throw Error(`Lời mời gửi đi của tài khoản mẫu ${i} đã thay đổi; dừng và giữ nguyên dữ liệu.`);
      }
    } else if (f.rowCount) throw Error(`Tài khoản mẫu ${i} đã có quan hệ với tài khoản đích; dừng và giữ nguyên dữ liệu.`);
    console.log(`Đã chuẩn bị hồ sơ và khóa cho tài khoản mẫu ${i}/${ACCOUNT_COUNT}.`);
  }
}
async function ensureRoot(peer, token, targetId) {
  const remote = await api("GET", `/friends/${targetId}/key-bundle`, token);
  if (remote.userId !== targetId || !remote.accountPublicKey) throw Error("Target account key bundle is missing.");
  const publicKey = verifyAccount(remote);
  const pair = pairKey(peer.accountKey, publicKey, peer.id, targetId);
  const conv = await api("POST", "/conversations", token, { type: "DIRECT", memberUserIds: [targetId] });
  const id = conv.id, version = conv.membershipVersion;
  const root = directKey(pair, id, version, peer.id, targetId); pair.fill(0);
  let own;
  try { own = await api("GET", `/conversations/${id}/key-epochs/${version}/envelope`, token); }
  catch (error) {
    if (error.code !== "CONVERSATION_KEY_ENVELOPE_NOT_FOUND") throw error;
    const recipients = await api("GET", `/conversations/${id}/recipient-devices`, token);
    if (!recipients.some(x => x.userId === targetId) || !recipients.some(x => x.deviceId === peer.deviceId)) throw Error("Conversation recipient devices are incomplete.");
    for (const recipient of recipients) verifyDevice(recipient);
    const epoch = crypto.randomUUID();
    await api("POST", `/conversations/${id}/key-epochs`, token, { membershipVersion: version, epochId: epoch, recipientEnvelopes: recipients.map(r => envelope(root, id, epoch, peer.deviceId, version, r)) });
    own = await api("GET", `/conversations/${id}/key-epochs/${version}/envelope`, token);
  }
  const received = unwrap(peer, id, version, own);
  if (!crypto.timingSafeEqual(root, received)) throw Error("Existing conversation root differs from the ECDH-derived key.");
  received.fill(0);
  await api("POST", `/conversations/${id}/key-epochs/${version}/ack`, token);
  return { id, version, root, type: "DIRECT", peers: [peer] };
}
async function ensurePeerFriendships(pool, state, tokens) {
  for (const group of GROUPS) {
    const owner = state.peers[group.indexes[0] - 1];
    for (const index of group.indexes.slice(1)) {
      const member = state.peers[index - 1];
      const result = await pool.query("SELECT friendship_status,requested_by_user_id FROM friendships WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)", [owner.id, member.id]);
      if (!result.rowCount) {
        await api("POST", `/friends/requests/${member.id}`, tokens.get(owner.id));
        await api("POST", `/friends/requests/${owner.id}/accept`, tokens.get(member.id));
      } else if (result.rows[0].friendship_status === "PENDING" && result.rows[0].requested_by_user_id === owner.id) {
        await api("POST", `/friends/requests/${owner.id}/accept`, tokens.get(member.id));
      } else if (result.rows[0].friendship_status !== "ACCEPTED") {
        throw Error("Quan hệ giữa các tài khoản mẫu có trạng thái không phù hợp.");
      }
    }
  }
}
async function ensureGroup(pool, state, target, group, tokens) {
  const peers = group.indexes.map(index => state.peers[index - 1]);
  const owner = peers[0], token = tokens.get(owner.id);
  const title = group.name;
  const found = await pool.query("SELECT id,membership_version,conversation_status FROM conversations WHERE conversation_type='GROUP' AND owner_user_id=$1 AND title=$2", [owner.id, title]);
  if (found.rowCount > 1) throw Error("Tìm thấy nhiều nhóm mẫu trùng tên; dừng để tránh tạo trùng.");
  let conversation;
  if (found.rowCount) {
    const row = found.rows[0];
    if (row.conversation_status !== "ACTIVE") throw Error("Nhóm mẫu hiện không hoạt động.");
    conversation = { id: row.id, membershipVersion: Number(row.membership_version) };
  } else {
    conversation = await api("POST", "/conversations", token, { type: "GROUP", title, memberUserIds: peers.slice(1).map(peer => peer.id) });
  }
  const members = await pool.query("SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'", [conversation.id]);
  const expected = new Set(peers.map(peer => peer.id));
  const targetPresent = members.rows.some(row => row.user_id === target.id);
  if (members.rowCount !== expected.size + Number(targetPresent) ||
      members.rows.some(row => row.user_id !== target.id && !expected.has(row.user_id))) {
    throw Error("Thành viên nhóm mẫu không khớp; dừng để bảo vệ dữ liệu.");
  }
  if (targetPresent) expected.add(target.id);
  const id = conversation.id, version = Number(conversation.membershipVersion);
  let own;
  try { own = await api("GET", `/conversations/${id}/key-epochs/${version}/envelope`, token); }
  catch (error) {
    if (error.code !== "CONVERSATION_KEY_ENVELOPE_NOT_FOUND") throw error;
    const recipients = await api("GET", `/conversations/${id}/recipient-devices`, token);
    for (const recipient of recipients) verifyDevice(recipient);
    if (![...expected].every(userId => recipients.some(recipient => recipient.userId === userId))) throw Error("Một thành viên nhóm không có thiết bị mã hóa hoạt động.");
    const root = crypto.randomBytes(32), epoch = crypto.randomUUID();
    try {
      await api("POST", `/conversations/${id}/key-epochs`, token, { membershipVersion: version, epochId: epoch, recipientEnvelopes: recipients.map(recipient => envelope(root, id, epoch, owner.deviceId, version, recipient)) });
    } finally { root.fill(0); }
    own = await api("GET", `/conversations/${id}/key-epochs/${version}/envelope`, token);
  }
  const root = unwrap(owner, id, version, own);
  const peerRoots = new Map();
  try {
    for (const peer of peers) {
      const wrapped = peer.id === owner.id ? own
        : await api("GET", `/conversations/${id}/key-epochs/${version}/envelope`, tokens.get(peer.id));
      const memberRoot = unwrap(peer, id, version, wrapped);
      if (!crypto.timingSafeEqual(root, memberRoot)) {
        memberRoot.fill(0);
        throw Error("Khóa của một thành viên nhóm không khớp.");
      }
      peerRoots.set(peer.id, memberRoot);
    }
    return { id, version, root, type: "GROUP", peers, peerRoots, title, targetPresent };
  } catch (error) {
    root.fill(0);
    for (const key of peerRoots.values()) key.fill(0);
    throw error;
  }
}
async function addTargetToGroup(conv, state, target, token, request = api) {
  if (conv.targetPresent) return;
  const owner = conv.peers[0];
  const operationId = stableUuid(`${state.run}|group-addition|${conv.id}|${target.id}`);
  const base = `/conversations/${conv.id}/member-additions`;
  const plan = await request("POST", base, token, { operationId, memberUserIds: [target.id] });
  if (plan.completed || plan.operationId !== operationId || Number(plan.membershipVersion) !== conv.version
      || !Array.isArray(plan.devices) || !plan.devices.length
      || new Set(plan.devices.map(device => device.deviceId)).size !== plan.devices.length
      || plan.devices.some(device => device.userId !== target.id)) {
    throw Error("Không thể xác minh thiết bị nhận khóa khi thêm vào nhóm mẫu.");
  }
  for (const recipient of plan.devices) verifyDevice(recipient);
  const epochs = await request("GET", `${base}/${operationId}/history?kind=EPOCH`, token);
  if (!Array.isArray(epochs) || epochs.length !== 1 || Number(epochs[0].membershipVersion) !== conv.version) {
    throw Error("Lịch sử khóa nhóm mẫu không khớp.");
  }
  for (const kind of ["MESSAGE", "ATTACHMENT"]) {
    const legacy = await request("GET", `${base}/${operationId}/history?kind=${kind}`, token);
    if (!Array.isArray(legacy) || legacy.length) throw Error("Nhóm mẫu có khóa lịch sử cũ không thuộc lần chạy này.");
  }
  const epoch = epochs[0].id;
  const envelopes = plan.devices.map(recipient => ({ ...additionEnvelope(conv.root, conv.id, epoch, owner, conv.version, recipient), kind: "EPOCH", itemId: epoch }));
  await request("POST", `${base}/${operationId}/envelopes`, token, { envelopes });
  await request("POST", `${base}/${operationId}/commit`, token);
  conv.targetPresent = true;
}
async function upload(peer, token, conv, index, image, state, request = api) {
  const id = stableUuid(`${state.run}|attachment|${conv.id}|${index}`);
  const bytes = await sampleAttachmentBytes(peer, image, false);
  const key = hkdf(conv.root, bytesUuid(id), `chatapp-v2|attachment-key|${conv.id}|${conv.version}|${id}`, 16);
  // Stable for retries; changed content receives a different nonce for the same attachment key.
  const nonce = attachmentNonce(peer, id, bytes);
  const aad = `chatapp-v1|attachment-chunk|${id}|${conv.version}|0`;
  const encrypted = encrypt(key, nonce, aad, bytes), wire = Buffer.concat([nonce, encrypted]), digest = b64(hash(wire));
  if (!decrypt(key, nonce, aad, encrypted).equals(bytes)) throw Error("Attachment encryption check failed.");
  key.fill(0);
  const protocolVersion = conv.type === "GROUP" ? 2 : 3;
  try { await request("POST", `/conversations/${conv.id}/attachments`, token, { attachmentId: id, membershipVersion: conv.version, protocolVersion, expectedSize: wire.length, expectedChunkCount: 1, ciphertextSha256: digest, recipientEnvelopes: [] }); }
  catch (error) { if (error.code !== "ATTACHMENT_ID_ALREADY_USED") throw error; }
  try {
    await request("PUT", `/attachments/${id}/chunks/0`, token, wire, { "Content-Type": "application/octet-stream", "X-Chunk-Sha256": digest });
    await request("POST", `/attachments/${id}/finalize`, token);
  } catch (error) {
    if (error.code !== "ATTACHMENT_NOT_UPLOADABLE") throw error;
    const manifest = await request("GET", `/attachments/${id}`, token);
    if (manifest.ciphertextSha256 !== digest || manifest.conversationId !== conv.id || manifest.uploaderDeviceId !== peer.deviceId) throw Error("Existing attachment does not match fixture.");
  }
  return { attachmentId: id, name: image ? "anh_chia_se.jpg" : "ghi_chu.txt", mimeType: image ? "image/jpeg" : "text/plain", originalSize: bytes.length };
}
async function sampleAttachmentBytes(peer, image, own) {
  if (!image) return Buffer.from(own
    ? "Ghi chú của mình\nMình đã xem thông tin và sẽ trao đổi thêm với mọi người.\n"
    : "Ghi chú cuộc hẹn\nMọi người kiểm tra thời gian và nhắn lại khi thuận tiện nhé.\n", "utf8");
  const file = own ? path.join(TEST_ASSET_DIR, "demo_seed_sample.jpg")
    : path.join(AVATAR_DIR, `avatar-${String(1 + (peer.index - 1) % AVATAR_COUNT).padStart(2, "0")}.jpg`);
  return fs.readFile(file);
}
function ownMessageIndex(conv, message, plain) {
  if (message.packetKind === "TEXT") {
    const index = Array.from({ length: SIDE_COUNT }, (_, n) => n)
      .find(n => !isAttachmentIndex(n) && ownText(n, conv.id) === plain);
    if (index !== undefined) return index;
  } else if (message.packetKind === "ATTACHMENT") {
    let metadata;
    try { metadata = JSON.parse(plain); } catch { throw Error("Thông tin tệp phía tài khoản đích không hợp lệ."); }
    for (const index of [1, 2]) {
      const expected = ownAttachmentId(conv.id, index);
      if (metadata.kind === "attachment" && metadata.files?.length === 1 && metadata.files[0].attachmentId === expected
          && message.attachmentIds?.length === 1 && message.attachmentIds[0] === expected) return index;
    }
  }
  throw Error("Cuộc trò chuyện mẫu có tin không thuộc lần chạy này; không thêm tin.");
}
function inspectHistory(conv, state, target, existing) {
  const expectedPeers = new Map(Array.from({ length: SIDE_COUNT }, (_, n) => [
    stableUuid(`${state.run}|message|${conv.id}|${n}`), { index: n, peer: conv.peers[n % conv.peers.length] },
  ]));
  const knownPeers = new Set(), knownOwn = new Set();
  for (const message of existing) {
    if (message.protocolVersion !== (conv.type === "GROUP" ? 2 : 3) || message.membershipVersion !== conv.version) throw Error("Phiên bản mã hóa cuộc trò chuyện không khớp.");
    const plain = verifyMessage(conv.root, conv.id, message);
    if (message.senderUserId === target.id) {
      const index = ownMessageIndex(conv, message, plain);
      if (knownOwn.has(index)) throw Error("Cuộc trò chuyện mẫu có tin trùng; không thêm tin.");
      knownOwn.add(index);
    } else {
      const planned = expectedPeers.get(message.clientMessageId);
      if (!planned || message.senderUserId !== planned.peer.id || message.senderDeviceId !== planned.peer.deviceId || knownPeers.has(message.clientMessageId)) throw Error("Cuộc trò chuyện mẫu có tin từ thành viên không khớp; không thêm tin.");
      const isAttachment = planned.index === 1 || planned.index === 2;
      if (isAttachment) {
        const metadata = JSON.parse(plain);
        const expectedAttachment = stableUuid(`${state.run}|attachment|${conv.id}|${planned.index}`);
        if (message.packetKind !== "ATTACHMENT" || metadata.files?.length !== 1 || metadata.files[0].attachmentId !== expectedAttachment || message.attachmentIds?.length !== 1 || message.attachmentIds[0] !== expectedAttachment) throw Error("Tệp đính kèm mẫu không khớp.");
      } else if (message.packetKind !== "TEXT" || plain !== demoText(planned.index, planned.peer.index, conv.id)) {
        throw Error("Nội dung tin mẫu không khớp.");
      }
      knownPeers.add(message.clientMessageId);
    }
  }
  return { knownPeers, knownOwn };
}
async function history(conversations, state, target, tokens, count, request = api) {
  for (const [position, conv] of conversations.entries()) {
    const ownerToken = tokens.get(conv.peers[0].id);
    const existing = await request("GET", `/conversations/${conv.id}/messages?latest=true&limit=100`, ownerToken);
    const { knownPeers, knownOwn } = inspectHistory(conv, state, target, existing);
    let remaining = 0;
    for (let n = 0; n < count; n++) if (!knownPeers.has(stableUuid(`${state.run}|message|${conv.id}|${n}`))) remaining++;
    if (existing.length + remaining + (SIDE_COUNT - knownOwn.size) > SIDE_COUNT * 2) throw Error("Cuộc trò chuyện mẫu đã có thêm tin ngoài kế hoạch; không thêm tin.");
    for (let n = 0; n < count; n++) {
      const messageId = stableUuid(`${state.run}|message|${conv.id}|${n}`);
      if (knownPeers.has(messageId)) continue;
      const peer = conv.peers[n % conv.peers.length], token = tokens.get(peer.id);
      const senderRoot = conv.type === "GROUP" ? conv.peerRoots.get(peer.id) : conv.root;
      if (!senderRoot) throw Error("Thành viên chưa mở được khóa nhóm.");
      let kind = "TEXT", plaintext = demoText(n, peer.index, conv.id), attachmentIds = [];
      if (n === 1 || n === 2) {
        const file = await upload(peer, token, { ...conv, root: senderRoot }, n, n === 1, state, request);
        kind = "ATTACHMENT"; plaintext = JSON.stringify({ kind: "attachment", files: [file] }); attachmentIds = [file.attachmentId];
      }
      const body = packet(senderRoot, conv.id, peer.deviceId, conv.version, messageId, kind, plaintext, conv.type === "GROUP" ? 2 : 3);
      body.attachmentIds = attachmentIds;
      await request("POST", `/conversations/${conv.id}/messages`, token, body);
    }
    console.log(`Đã chuẩn bị ${count}/${SIDE_COUNT} tin từ phía bạn bè cho cuộc trò chuyện ${position + 1}/${conversations.length}.`);
  }
}
async function audit(pool, state, target) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY");
    const account = await targetRow(client, target.email);
    if (account.id !== target.id) throw Error("Tài khoản đích đã thay đổi.");
    const avatars = await client.query("SELECT user_id,content_type,image_bytes,byte_size,sha256 FROM profile_avatars WHERE user_id=ANY($1::uuid[])", [state.peers.map(peer => peer.id)]);
    if (avatars.rowCount !== ACCOUNT_COUNT || avatars.rows.some(avatar =>
      avatar.content_type !== "image/jpeg" || !Buffer.isBuffer(avatar.image_bytes)
      || avatar.image_bytes.length !== Number(avatar.byte_size) || !hash(avatar.image_bytes).equals(avatar.sha256))) {
      throw Error("Một tài khoản mẫu thiếu ảnh đại diện hoặc dữ liệu ảnh không hợp lệ.");
    }
    const profiles = await client.query("SELECT id,display_name,birth_date::text AS birth_date,gender,bio FROM user_accounts WHERE id=ANY($1::uuid[])", [state.peers.map(peer => peer.id)]);
    if (profiles.rowCount !== ACCOUNT_COUNT || profiles.rows.some(row => !row.display_name || !row.birth_date || !row.gender || !row.bio)) {
      throw Error("Một tài khoản mẫu thiếu thông tin cơ bản.");
    }
    const targetKey = await client.query("SELECT account_ecdh_public_key FROM user_accounts WHERE id=$1", [target.id]);
    const accountPublic = crypto.createPublicKey({ key: targetKey.rows[0].account_ecdh_public_key, type: "spki", format: "der" });
    const env = dotenv.parse(await fs.readFile(path.join(BACKEND, ".env")));
    const storageRoot = path.resolve(BACKEND, env.CHATAPP_STORAGE_ROOT || "storage");
    const plans = [];
    for (let i = 0; i < ACCOUNT_COUNT; i++) {
      const peer = state.peers[i];
      const friendship = await client.query("SELECT friendship_status,requested_by_user_id FROM friendships WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)", [peer.id, target.id]);
      if (i < FRIEND_COUNT + REQUEST_COUNT) {
        const expectedStatus = i < FRIEND_COUNT ? "ACCEPTED" : "PENDING";
        if (friendship.rowCount !== 1 || friendship.rows[0].friendship_status !== expectedStatus || friendship.rows[0].requested_by_user_id !== peer.id) throw Error("Trạng thái bạn bè hoặc lời mời mẫu không khớp.");
      } else if (i < FRIEND_COUNT + REQUEST_COUNT + OUTGOING_COUNT) {
        if (friendship.rowCount !== 1 || friendship.rows[0].friendship_status !== "PENDING" || friendship.rows[0].requested_by_user_id !== target.id) {
          throw Error("Lời mời gửi đi của tài khoản đích không khớp.");
        }
      } else if (friendship.rowCount !== 0) throw Error("Tài khoản chưa kết bạn đã có quan hệ với tài khoản đích.");
      const result = await client.query("SELECT id,membership_version FROM conversations WHERE conversation_type='DIRECT' AND direct_user_low_id=LEAST($1::uuid,$2::uuid) AND direct_user_high_id=GREATEST($1::uuid,$2::uuid)", [peer.id, target.id]);
      if (i < FRIEND_COUNT) {
        if (result.rowCount !== 1) throw Error("Không tìm thấy cuộc trò chuyện riêng mẫu.");
        plans.push({ id: result.rows[0].id, version: Number(result.rows[0].membership_version), type: "DIRECT", peers: [peer] });
      } else if (result.rowCount !== 0) throw Error("Lời mời chờ không được có cuộc trò chuyện riêng.");
    }
    for (const group of GROUPS) {
      const peers = group.indexes.map(i => state.peers[i - 1]);
      const title = group.name;
      const result = await client.query("SELECT id,membership_version FROM conversations WHERE conversation_type='GROUP' AND conversation_status='ACTIVE' AND owner_user_id=$1 AND title=$2", [peers[0].id, title]);
      if (result.rowCount !== 1) throw Error("Không tìm thấy nhóm mẫu duy nhất.");
      const members = await client.query("SELECT user_id FROM conversation_members WHERE conversation_id=$1 AND member_status='ACTIVE'", [result.rows[0].id]);
      const expected = new Set([target.id, ...peers.map(peer => peer.id)]);
      if (members.rowCount !== expected.size || members.rows.some(row => !expected.has(row.user_id))) throw Error("Thành viên nhóm mẫu không khớp.");
      plans.push({ id: result.rows[0].id, version: Number(result.rows[0].membership_version), type: "GROUP", peers });
    }
    let total = 0, targetMessages = 0, peerMessages = 0, attachments = 0;
    let shortCount = 0, longCount = 0;
    for (const conv of plans) {
      const owner = conv.peers[0];
      const epochs = await client.query("SELECT e.epoch_id,k.sender_device_id,k.ephemeral_public_key,k.hkdf_salt,k.nonce,k.encrypted_conversation_key FROM conversation_key_epochs e JOIN conversation_key_envelopes k ON k.conversation_id=e.conversation_id AND k.membership_version=e.membership_version WHERE e.conversation_id=$1 AND e.membership_version=$2 AND k.recipient_device_id=$3", [conv.id, conv.version, owner.deviceId]);
      if (epochs.rowCount !== 1) throw Error("Thiếu khóa cuộc trò chuyện mẫu.");
      const e = epochs.rows[0];
      const root = unwrap(owner, conv.id, conv.version, { epochId: e.epoch_id, senderDeviceId: e.sender_device_id, recipientEnvelope: { ephemeralPublicKey: b64(e.ephemeral_public_key), hkdfSalt: b64(e.hkdf_salt), nonce: b64(e.nonce), encryptedContentKey: b64(e.encrypted_conversation_key) } });
      try {
        if (conv.type === "DIRECT") {
          const pair = pairKey(owner.accountKey, accountPublic, owner.id, target.id);
          const derived = directKey(pair, conv.id, conv.version, owner.id, target.id);
          pair.fill(0);
          if (!crypto.timingSafeEqual(root, derived)) throw Error("Khóa chat riêng không khớp với ECDH.");
          derived.fill(0);
        } else {
          for (const peer of conv.peers.slice(1)) {
            const wrapped = await client.query("SELECT e.epoch_id,k.sender_device_id,k.ephemeral_public_key,k.hkdf_salt,k.nonce,k.encrypted_conversation_key FROM conversation_key_epochs e JOIN conversation_key_envelopes k ON k.conversation_id=e.conversation_id AND k.membership_version=e.membership_version WHERE e.conversation_id=$1 AND e.membership_version=$2 AND k.recipient_device_id=$3", [conv.id, conv.version, peer.deviceId]);
            if (wrapped.rowCount !== 1) throw Error("Thiếu khóa cho thành viên nhóm mẫu.");
            const w = wrapped.rows[0];
            const memberRoot = unwrap(peer, conv.id, conv.version, { epochId: w.epoch_id, senderDeviceId: w.sender_device_id, recipientEnvelope: { ephemeralPublicKey: b64(w.ephemeral_public_key), hkdfSalt: b64(w.hkdf_salt), nonce: b64(w.nonce), encryptedContentKey: b64(w.encrypted_conversation_key) } });
            try { if (!crypto.timingSafeEqual(root, memberRoot)) throw Error("Khóa thành viên nhóm không khớp."); }
            finally { memberRoot.fill(0); }
          }
        }
        const expectedDevices = await client.query("SELECT d.id,k.recipient_device_id FROM devices d JOIN conversation_members m ON m.user_id=d.user_id AND m.conversation_id=$1 AND m.member_status='ACTIVE' LEFT JOIN conversation_key_envelopes k ON k.conversation_id=m.conversation_id AND k.membership_version=$2 AND k.recipient_device_id=d.id WHERE d.device_status='ACTIVE'", [conv.id, conv.version]);
        if (!expectedDevices.rowCount || expectedDevices.rows.some(row => !row.recipient_device_id)) throw Error("Chưa có đủ khóa cho thiết bị thành viên.");
        const messages = await client.query("SELECT m.client_message_id,m.sender_device_id,m.membership_version,m.protocol_version,m.packet_kind,m.nonce,m.ciphertext,d.user_id, " +
          "ARRAY(SELECT ma.attachment_id FROM message_attachments ma WHERE ma.message_id=m.id ORDER BY ma.attachment_id) AS attachment_ids " +
          "FROM encrypted_messages m JOIN devices d ON d.id=m.sender_device_id WHERE m.conversation_id=$1 ORDER BY m.sequence_number", [conv.id]);
        if (messages.rowCount !== SIDE_COUNT * 2) throw Error("Số tin trong một cuộc trò chuyện không phải 56.");
        const expectedPeers = new Map(Array.from({ length: SIDE_COUNT }, (_, n) => [stableUuid(state.run + "|message|" + conv.id + "|" + n), { index: n, peer: conv.peers[n % conv.peers.length] }]));
        const ownSeen = new Set(), peerSeen = new Set();
        for (const m of messages.rows) {
          const protocol = Number(m.protocol_version);
          if (protocol !== (conv.type === "GROUP" ? 2 : 3) || Number(m.membership_version) !== conv.version) throw Error("Giao thức mã hóa cuộc trò chuyện không khớp.");
          const plain = verifyMessage(root, conv.id, { clientMessageId: m.client_message_id, senderDeviceId: m.sender_device_id, membershipVersion: conv.version, protocolVersion: protocol, packetKind: m.packet_kind, nonce: b64(m.nonce), ciphertext: b64(m.ciphertext) });
          if (m.user_id === target.id) {
            const ownIndex = ownMessageIndex(conv, { packetKind: m.packet_kind, attachmentIds: m.attachment_ids }, plain);
            if (ownSeen.has(ownIndex)) throw Error("Tin phía tài khoản đích bị trùng.");
            ownSeen.add(ownIndex);
          } else {
            const planned = expectedPeers.get(m.client_message_id);
            if (!planned || planned.peer.id !== m.user_id || peerSeen.has(m.client_message_id)) throw Error("Tin phía bạn bè không khớp.");
            if (planned.index === 1 || planned.index === 2) {
              const metadata = JSON.parse(plain);
              const attachmentId = stableUuid(state.run + "|attachment|" + conv.id + "|" + planned.index);
              if (m.packet_kind !== "ATTACHMENT" || metadata.files?.length !== 1 || metadata.files[0].attachmentId !== attachmentId) throw Error("Thông tin tệp mẫu không khớp.");
            } else if (m.packet_kind !== "TEXT" || plain !== demoText(planned.index, planned.peer.index, conv.id)) throw Error("Nội dung tin mẫu không khớp.");
            peerSeen.add(m.client_message_id);
          }
          if (m.packet_kind === "TEXT") {
            if (plain.length < 40) shortCount++;
            if (plain.length > 100) longCount++;
          }
        }
        if (ownSeen.size !== SIDE_COUNT || peerSeen.size !== SIDE_COUNT) throw Error("Hai phía chưa có cùng số lượng tin.");
        const files = await client.query("SELECT a.id,a.uploader_device_id,a.protocol_version,a.attachment_status,a.ciphertext_sha256,c.relative_path,c.ciphertext_sha256 AS chunk_hash FROM attachments a JOIN attachment_chunks c ON c.attachment_id=a.id AND c.chunk_index=0 JOIN message_attachments ma ON ma.attachment_id=a.id JOIN encrypted_messages m ON m.id=ma.message_id WHERE a.conversation_id=$1", [conv.id]);
        if (files.rowCount !== 4) throw Error("Một cuộc trò chuyện cần ảnh và tệp từ cả hai phía.");
        for (const file of files.rows) {
          const localPath = path.resolve(storageRoot, file.relative_path);
          if (!localPath.startsWith(storageRoot + path.sep) || Number(file.protocol_version) !== (conv.type === "GROUP" ? 2 : 3) || file.attachment_status !== "READY") throw Error("Thông tin tệp mã hóa không hợp lệ.");
          const wire = await fs.readFile(localPath);
          if (!hash(wire).equals(file.ciphertext_sha256) || !hash(wire).equals(file.chunk_hash)) throw Error("Mã kiểm tra tệp đính kèm không khớp.");
          const isOwn = file.id === ownAttachmentId(conv.id, 1) || file.id === ownAttachmentId(conv.id, 2);
          const image = file.id === (isOwn ? ownAttachmentId(conv.id, 1) : stableUuid(state.run + "|attachment|" + conv.id + "|1"));
          if (!image && file.id !== (isOwn ? ownAttachmentId(conv.id, 2) : stableUuid(state.run + "|attachment|" + conv.id + "|2"))) throw Error("Tệp đính kèm không thuộc lần chạy.");
          const key = hkdf(root, bytesUuid(file.id), "chatapp-v2|attachment-key|" + conv.id + "|" + conv.version + "|" + file.id, 16);
          const actual = decrypt(key, wire.subarray(0, 12), "chatapp-v1|attachment-chunk|" + file.id + "|" + conv.version + "|0", wire.subarray(12));
          key.fill(0);
          const sender = conv.peers[(image ? 1 : 2) % conv.peers.length];
          if (!isOwn && file.uploader_device_id !== sender.deviceId) throw Error("Người gửi tệp mẫu không khớp.");
          const expected = await sampleAttachmentBytes(sender, image, isOwn);
          if (!actual.equals(expected)) throw Error("Nội dung tệp sau giải mã không khớp.");
        }
        total += messages.rowCount; targetMessages += ownSeen.size; peerMessages += peerSeen.size; attachments += files.rowCount;
      } finally { root.fill(0); }
    }
    await client.query("ROLLBACK");
    const summary = { acceptedFriends: FRIEND_COUNT, pendingIncoming: REQUEST_COUNT, pendingOutgoing: OUTGOING_COUNT, notFriends: ACCOUNT_COUNT - FRIEND_COUNT - REQUEST_COUNT - OUTGOING_COUNT, avatars: avatars.rowCount, directChats: FRIEND_COUNT, groups: GROUPS.length, membersPerGroup: 10, messages: total, targetMessages, peerMessages, messagesPerConversation: SIDE_COUNT * 2, images: attachments / 2, files: attachments / 2, shortTexts: shortCount, longTexts: longCount, decrypted: true };
    console.log(JSON.stringify(summary, null, 2));
    return summary;
  } catch (error) { await client.query("ROLLBACK"); throw error; }
  finally { client.release(); }
}
function normalizeEmail(input) {
  const email = String(input || "").trim().toLowerCase();
  if (email.length > 254 || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    throw Error("Email không hợp lệ. Hãy nhập email của tài khoản đang hoạt động.");
  }
  return email;
}
async function legacyAvatarState(target) {
  const filename = path.join(BACKEND, "storage", "local-john-e2ee-demo", "identity-v1.dpapi");
  let encrypted;
  try { encrypted = await fs.readFile(filename); }
  catch (error) { if (error.code === "ENOENT") return null; throw error; }
  const state = JSON.parse(protect(encrypted, "Unprotect").toString("utf8"));
  if (state.version !== 1 || typeof state.targetEmail !== "string" || !Array.isArray(state.peers)) {
    throw Error("Không nhận diện được dữ liệu tài khoản mẫu phiên bản cũ.");
  }
  return state.targetEmail.trim().toLowerCase() === target.email ? state : null;
}
async function previousAvatarState(target) {
  const scope = hash(Buffer.from(`${target.email}|${target.id}`, "utf8")).toString("hex");
  const filename = path.join(BACKEND, "storage", "local-e2ee-demo-v2", scope, "identity-v2.dpapi");
  let encrypted;
  try { encrypted = await fs.readFile(filename); }
  catch (error) { if (error.code === "ENOENT") return null; throw error; }
  const state = JSON.parse(protect(encrypted, "Unprotect").toString("utf8"));
  if (state.version !== 2 || state.targetEmail !== target.email || state.targetId !== target.id || !Array.isArray(state.peers)) {
    throw Error("Không nhận diện được dữ liệu tài khoản mẫu phiên bản trước.");
  }
  return state;
}
async function addAvatarsToExisting(pool, target) {
  const samples = await loadAvatarSamples();
  const lock = await pool.connect();
  const lockKey = "chatapp-e2ee-demo-v3:" + target.id;
  try {
    const acquired = await lock.query("SELECT pg_try_advisory_lock(hashtextextended($1,0)) AS ok", [lockKey]);
    if (!acquired.rows[0].ok) throw Error("Một lần tạo dữ liệu khác cho tài khoản này đang chạy.");
    try {
      const states = [];
      try { states.push({ value: await vault(target, false), legacy: false }); }
      catch (error) { if (error.code !== "DEMO_VAULT_NOT_FOUND") throw error; }
      const previous = await previousAvatarState(target);
      if (previous) states.push({ value: previous, legacy: false });
      const legacy = await legacyAvatarState(target);
      if (legacy) states.push({ value: legacy, legacy: true });
      if (!states.length) throw Error("Không tìm thấy dữ liệu tài khoản mẫu cho email này trên máy hiện tại.");

      const candidates = new Map();
      for (const item of states) {
        for (const peer of item.value.peers) {
          if (!Number.isInteger(peer.index) || peer.index < 1 || peer.index > ACCOUNT_COUNT) continue;
          if (typeof peer.id !== "string" || typeof peer.email !== "string" || typeof peer.handle !== "string") {
            throw Error("Thông tin tài khoản mẫu không hợp lệ.");
          }
          const found = await pool.query(
            "SELECT u.id,u.email,u.handle,u.account_status,EXISTS (SELECT 1 FROM friendships f " +
            "WHERE f.user_low_id=LEAST(u.id,$2::uuid) AND f.user_high_id=GREATEST(u.id,$2::uuid)) AS related " +
            "FROM user_accounts u WHERE u.id=$1", [peer.id, target.id],
          );
          if (!found.rowCount) continue;
          const row = found.rows[0];
          if (row.email !== peer.email || row.handle !== peer.handle || row.account_status !== "ACTIVE") {
            throw Error("Một tài khoản mẫu đã thay đổi danh tính hoặc không còn hoạt động; không cập nhật tài khoản đó.");
          }
          if (!item.legacy || row.related) candidates.set(peer.id, peer);
        }
      }
      if (!candidates.size) throw Error("Không tìm thấy tài khoản mẫu đang hoạt động của email đã nhập.");
      let added = 0;
      for (const peer of candidates.values()) {
        const token = await login(peer);
        if (await ensureDemoAvatar(peer, token, samples)) added++;
      }
      console.log(`Đã kiểm tra ${candidates.size} tài khoản mẫu: thêm ${added} avatar, giữ ${candidates.size - added} avatar đã có.`);
    } finally { await lock.query("SELECT pg_advisory_unlock(hashtextextended($1,0))", [lockKey]); }
  } finally { lock.release(); }
}
async function runDemo(pool, target, prompt) {
  const avatarSamples = await loadAvatarSamples();
  const serial = await selectDevice(prompt);
  prepareInstrumentation(serial);
  await instrument(serial, target, "check");
  console.log("Đã xác nhận tài khoản, thiết bị và khóa trên ứng dụng Android.");
  const lock = await pool.connect();
  const conversations = [];
  try {
    const lockKey = "chatapp-e2ee-demo-v3:" + target.id;
    const acquired = await lock.query("SELECT pg_try_advisory_lock(hashtextextended($1,0)) AS ok", [lockKey]);
    if (!acquired.rows[0].ok) throw Error("Một lần tạo dữ liệu khác cho tài khoản này đang chạy.");
    try {
      const state = await vault(target, true);
      const tokens = new Map();
      await prepare(pool, state, target, 1, ACCOUNT_COUNT, tokens, avatarSamples);
      const acceptedIds = state.peers.slice(0, FRIEND_COUNT).map(peer => peer.id);
      await instrument(serial, target, "accept", acceptedIds);
      for (let i = FRIEND_COUNT; i < FRIEND_COUNT + REQUEST_COUNT; i++) {
        const peer = state.peers[i];
        const relation = await pool.query("SELECT friendship_status,requested_by_user_id FROM friendships WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)", [target.id, peer.id]);
        if (relation.rowCount !== 1 || relation.rows[0].friendship_status !== "PENDING" || relation.rows[0].requested_by_user_id !== peer.id) throw Error("Một lời mời mẫu đã đổi trạng thái; dừng và giữ nguyên dữ liệu hiện có.");
      }
      const outgoing = state.peers.slice(FRIEND_COUNT + REQUEST_COUNT, FRIEND_COUNT + REQUEST_COUNT + OUTGOING_COUNT);
      const missingOutgoing = [];
      for (const peer of outgoing) {
        const relation = await pool.query("SELECT friendship_status,requested_by_user_id FROM friendships WHERE user_low_id=LEAST($1::uuid,$2::uuid) AND user_high_id=GREATEST($1::uuid,$2::uuid)", [target.id, peer.id]);
        if (!relation.rowCount) missingOutgoing.push(peer.id);
        else if (relation.rows[0].friendship_status !== "PENDING" || relation.rows[0].requested_by_user_id !== target.id) {
          throw Error("Một lời mời gửi đi đã đổi trạng thái; dừng và giữ nguyên dữ liệu hiện có.");
        }
      }
      if (missingOutgoing.length) await instrument(serial, target, "request", missingOutgoing);
      await ensurePeerFriendships(pool, state, tokens);
      for (let i = 0; i < FRIEND_COUNT; i++) {
        const peer = state.peers[i];
        conversations.push(await ensureRoot(peer, tokens.get(peer.id), target.id));
      }
      for (const group of GROUPS) {
        const conversation = await ensureGroup(pool, state, target, group, tokens);
        conversations.push(conversation);
        // Existing members exchange a message and an image before inviting the target.
        await history([conversation], state, target, tokens, 2);
        await addTargetToGroup(conversation, state, target, tokens.get(conversation.peers[0].id));
      }
      const conversationIds = conversations.map(conv => conv.id);
      for (let count = 2; count <= SIDE_COUNT; count += 2) {
        await history(conversations, state, target, tokens, count);
        await instrument(serial, target, "send", conversationIds, count);
      }
      console.log("Đang đối chiếu tin hai phía, khóa và tệp đính kèm...");
      await audit(pool, state, target);
      console.log("Tạo dữ liệu mẫu hoàn tất. Nếu danh sách chưa cập nhật, hãy mở lại ứng dụng.");
    } finally {
      for (const conv of conversations) {
        conv.root.fill(0);
        if (conv.peerRoots) for (const key of conv.peerRoots.values()) key.fill(0);
      }
      await lock.query("SELECT pg_advisory_unlock(hashtextextended($1,0))", [lockKey]);
    }
  } finally { lock.release(); }
}
async function selfTest() {
  const a = { id: crypto.randomUUID(), accountKey: makeKey(), agreementKey: makeKey(), deviceId: crypto.randomUUID() };
  const b = { id: crypto.randomUUID(), accountKey: makeKey(), agreementKey: makeKey(), deviceId: crypto.randomUUID() };
  const pa = pairKey(a.accountKey, crypto.createPublicKey(b.accountKey), a.id, b.id);
  const pb = pairKey(b.accountKey, crypto.createPublicKey(a.accountKey), b.id, a.id);
  if (!pa.equals(pb)) throw Error("Pair-key derivation failed.");
  const conversation = crypto.randomUUID(), epoch = crypto.randomUUID(), root = directKey(pa, conversation, 1, a.id, b.id);
  const item = envelope(root, conversation, epoch, a.deviceId, 1, { deviceId: b.deviceId, agreementPublicKey: b64(publicBytes(b.agreementKey)) });
  const result = unwrap(b, conversation, 1, { epochId: epoch, senderDeviceId: a.deviceId, recipientEnvelope: item });
  if (!root.equals(result)) throw Error("Envelope round-trip failed.");
  for (const protocol of [2, 3]) {
    const message = packet(root, conversation, a.deviceId, 1, crypto.randomUUID(), "TEXT", "Kiểm thử dữ liệu mẫu", protocol);
    if (verifyMessage(root, conversation, { ...message, senderDeviceId: a.deviceId }) !== "Kiểm thử dữ liệu mẫu") throw Error("Message round-trip failed.");
  }
  if (SIDE_COUNT * 2 < 50 || SIDE_COUNT * 2 > 60 || GROUPS.length !== 3) throw Error("Demo counts are invalid.");
  if (!Array.from({ length: SIDE_COUNT }, (_, i) => demoText(i, 1)).some(text => text.length < 40) ||
      !Array.from({ length: SIDE_COUNT }, (_, i) => demoText(i, 1)).some(text => text.length > 100)) throw Error("Demo text variety is missing.");
  console.log("Self-test passed: account ECDH, envelopes, group/direct encryption, counts and text variety.");
}
async function main() {
  const mode = process.argv[2] || "run";
  if (mode === "self-test") return selfTest();
  if (!["run", "audit", "avatars"].includes(mode) || process.argv.length > 3) throw Error("Cách dùng: node scripts/seed-john-e2ee-demo.cjs [run|avatars|audit|self-test]");
  const prompt = readline.createInterface({ input: process.stdin, output: process.stdout });
  let pool;
  try {
    const email = normalizeEmail(await prompt.question("Nhập email tài khoản đã có: "));
    pool = new Pool(await dbConfig());
    const target = await targetRow(pool, email);
    if (mode === "avatars") {
      await addAvatarsToExisting(pool, target);
    } else if (mode === "audit") {
      const state = await vault(target, false);
      await audit(pool, state, target);
    } else {
      await runDemo(pool, target, prompt);
    }
  } finally {
    prompt.close();
    if (pool) await pool.end();
  }
}
if (require.main === module) {
  main().catch(error => { console.error("Đã dừng tạo dữ liệu mẫu: " + error.message); process.exitCode = 1; });
}
module.exports = { normalizeEmail, vault, demoText, ownText, dialogueFor, username, deviceBundle, packet, verifyMessage, pairKey, directKey, envelope, additionEnvelope, unwrap, inspectHistory, ownMessageIndex, ownAttachmentId, addTargetToGroup, history, instrument, attachmentNonce, loadAvatarSamples, ensureDemoAvatar, makePng, stableUuid, SIDE_COUNT, FRIEND_COUNT, REQUEST_COUNT, OUTGOING_COUNT, ACCOUNT_COUNT, AVATAR_COUNT, GROUPS, PEOPLE };
