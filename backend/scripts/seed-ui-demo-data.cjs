"use strict";

// Additive, repeatable local UI fixtures for the supported demo accounts.
// The script refuses every database target except localhost:5434/chatapp.
// Demo account password hashes and device private keys are never printed or persisted.

const argon2 = require("argon2");
const crypto = require("node:crypto");
const dotenv = require("dotenv");
const fs = require("node:fs/promises");
const path = require("node:path");
const zlib = require("node:zlib");
const { Pool } = require("pg");

const BACKEND_ROOT = path.resolve(__dirname, "..");
const SEED_TAG = "chatapp-ui411-large-ui-fixture-v1";
const TARGET_EMAIL = "tranhoang411543@gmail.com";
const SUPPORTED_TARGET_EMAILS = new Set([
  TARGET_EMAIL,
  "wallnutz1313@gmail.com",
]);
const ACCOUNT_COUNT = 20;
const DIRECT_FRIEND_COUNT = 14;
const INCOMING_REQUEST_COUNT = 3;
const MESSAGES_PER_CONVERSATION = 60;
const GROUPS = [
  { title: "UI 411 · Kế hoạch cuối tuần", peerIndexes: [0, 1, 2, 3, 4, 5] },
  { title: "UI 411 · Nhóm bạn thân", peerIndexes: [3, 4, 5, 6, 7, 8] },
  { title: "UI 411 · Chia sẻ ảnh", peerIndexes: [6, 7, 8, 9, 10, 11] },
];
const DEMO_NAMES = [
  "Nguyễn Minh Anh", "Trần Gia Huy", "Lê Phương Linh", "Phạm Tuấn Kiệt", "Hoàng Bảo Ngọc",
  "Võ Đức Anh", "Đặng Thảo Vy", "Bùi Quốc Bảo", "Đỗ Hà My", "Ngô Thanh Tùng",
  "Dương Khánh An", "Lý Mai Chi", "Trịnh Nhật Nam", "Phan Ngọc Hân", "Vũ Minh Khang",
  "Đinh Quỳnh Anh", "Cao Hoàng Long", "Lâm Bảo Trân", "Mai Anh Thư", "Tạ Đức Minh",
  "Nguyễn Hải Yến", "Trương Gia Bảo", "Đoàn Thu Hà", "Hồ Quang Vinh", "Lương Ngọc Mai",
  "Vương Hữu Phúc", "Chu Phương Thảo", "Tôn Minh Đức", "La Khánh Vy", "Đào Trung Hiếu",
  "Lê Hoài An", "Phạm Quốc Đạt", "Nguyễn Thùy Dung", "Trần Nhật Minh", "Bạch Ngọc Lan",
];
const DEVICE_LABELS = [
  "Pixel 8 · Android", "Samsung Galaxy A55", "Google Pixel 7a", "Xiaomi 14",
  "OPPO Reno 12", "Android emulator", "Samsung Galaxy S24", "Redmi Note 13",
];
const CITIES = ["Hà Nội", "Đà Nẵng", "TP. Hồ Chí Minh", "Cần Thơ", "Hải Phòng"];
const FRIENDLY_TEXTS = [
  "Chào {target}, hôm nay bạn thế nào?",
  "Mình vừa xem ảnh bạn gửi, đẹp quá!",
  "Cuối tuần này mọi người có rảnh không?",
  "Mình đã gửi thông tin vào nhóm nhé.",
  "Cảm ơn bạn, mình nhận được rồi.",
  "Để mình kiểm tra rồi trả lời bạn sau nhé.",
  "Hay quá, khi nào xong mình báo mọi người.",
  "Chúc bạn một ngày vui vẻ nha!",
];
const OWN_TEXTS = [
  "Chào bạn, mình vẫn ổn, cảm ơn nhé!",
  "Ừ, mình cũng thấy bức ảnh đó rất đẹp.",
  "Mình rảnh vào chiều thứ bảy nhé.",
  "Ok, mình đã xem nội dung rồi.",
  "Không có gì, khi nào cần cứ nhắn mình.",
  "Được nhé, mình chờ tin của bạn.",
  "Mình đồng ý với kế hoạch đó.",
  "Cảm ơn, chúc bạn buổi tối vui vẻ!",
];
const GROUP_TEXTS = [
  "Mọi người xem giúp mình lịch này nhé.",
  "Mình đồng ý, chọn phương án đó đi.",
  "Ai có thêm ảnh thì gửi vào đây nha.",
  "Mình sẽ chuẩn bị phần của mình.",
  "Cảm ơn cả nhóm, thông tin hữu ích lắm.",
  "Tối nay mình cập nhật tiến độ nhé.",
  "Nhớ báo mọi người nếu có thay đổi nha.",
  "Chốt vậy nhé, hẹn gặp mọi người!",
];

function stableUuid(seed) {
  const bytes = crypto.createHash("sha256").update(seed, "utf8").digest().subarray(0, 16);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = bytes.toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function uuidBytes(value) {
  return Buffer.from(value.replaceAll("-", ""), "hex");
}

function int32(value) {
  const result = Buffer.alloc(4);
  result.writeInt32BE(value, 0);
  return result;
}

function hkdfSha256(inputKeyMaterial, salt, info, length) {
  const normalizedSalt = salt || Buffer.alloc(32);
  const pseudorandomKey = crypto.createHmac("sha256", normalizedSalt).update(inputKeyMaterial).digest();
  let previous = Buffer.alloc(0);
  const blocks = [];
  let total = 0;
  for (let counter = 1; total < length; counter += 1) {
    previous = crypto.createHmac("sha256", pseudorandomKey)
      .update(previous)
      .update(info)
      .update(Buffer.from([counter]))
      .digest();
    blocks.push(previous);
    total += previous.length;
  }
  const output = Buffer.concat(blocks, total).subarray(0, length);
  pseudorandomKey.fill(0);
  previous.fill(0);
  return output;
}

function aesGcmEncrypt(key, nonce, aad, plaintext) {
  const cipher = crypto.createCipheriv("aes-128-gcm", key, nonce);
  cipher.setAAD(aad);
  const body = Buffer.concat([cipher.update(plaintext), cipher.final()]);
  return Buffer.concat([body, cipher.getAuthTag()]);
}

function aesGcmDecrypt(key, nonce, aad, ciphertextAndTag) {
  const tagLength = 16;
  const decipher = crypto.createDecipheriv("aes-128-gcm", key, nonce);
  decipher.setAAD(aad);
  decipher.setAuthTag(ciphertextAndTag.subarray(ciphertextAndTag.length - tagLength));
  return Buffer.concat([
    decipher.update(ciphertextAndTag.subarray(0, ciphertextAndTag.length - tagLength)),
    decipher.final(),
  ]);
}

function createEnvelope(contentKey, purpose, conversationId, contentId, senderDeviceId, version, recipient) {
  const recipientPublicKey = crypto.createPublicKey({
    key: recipient.agreement_public_key,
    format: "der",
    type: "spki",
  });
  const ephemeral = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const ephemeralPublicKey = ephemeral.publicKey.export({ format: "der", type: "spki" });
  const sharedSecret = crypto.diffieHellman({ privateKey: ephemeral.privateKey, publicKey: recipientPublicKey });
  const salt = crypto.randomBytes(32);
  const recipientDeviceId = String(recipient.id).toLowerCase();
  const info = Buffer.from(
    `chatapp-v1|${purpose}-key|${conversationId}|${contentId}|${senderDeviceId}|${version}|${recipientDeviceId}`,
    "utf8",
  );
  const aad = Buffer.from(
    `chatapp-v1|${purpose}-envelope|${conversationId}|${contentId}|${senderDeviceId}|${version}|${recipientDeviceId}`,
    "utf8",
  );
  const wrappingKey = hkdfSha256(sharedSecret, salt, info, 16);
  const nonce = crypto.randomBytes(12);
  const encryptedContentKey = aesGcmEncrypt(wrappingKey, nonce, aad, contentKey);
  sharedSecret.fill(0);
  wrappingKey.fill(0);
  return {
    recipient_device_id: recipientDeviceId,
    ephemeral_public_key: ephemeralPublicKey,
    hkdf_salt: salt,
    nonce,
    encrypted_content_key: encryptedContentKey,
  };
}

function createMessage(conversationKey, conversationId, senderDeviceId, messageId, version, packetKind, plaintext) {
  const keyInfo = Buffer.from(
    `chatapp-v2|message-key|${conversationId}|${version}|${packetKind}|${messageId}`,
    "utf8",
  );
  const aad = Buffer.from(
    `chatapp-v2|message|${conversationId}|${senderDeviceId}|${messageId}|${version}|${packetKind}`,
    "utf8",
  );
  const contentKey = hkdfSha256(conversationKey, uuidBytes(messageId), keyInfo, 16);
  const nonce = crypto.randomBytes(12);
  const plaintextBytes = Buffer.from(plaintext, "utf8");
  const ciphertext = aesGcmEncrypt(contentKey, nonce, aad, plaintextBytes);
  const roundTrip = aesGcmDecrypt(contentKey, nonce, aad, ciphertext);
  contentKey.fill(0);
  if (!roundTrip.equals(plaintextBytes)) throw new Error("Message encryption round-trip check failed.");
  roundTrip.fill(0);
  return { nonce, ciphertext };
}

function deriveFileKey(conversationKey, conversationId, attachmentId, version) {
  const info = Buffer.from(
    `chatapp-v2|attachment-key|${conversationId}|${version}|${attachmentId}`,
    "utf8",
  );
  return hkdfSha256(conversationKey, uuidBytes(attachmentId), info, 16);
}

function makePng(seed) {
  const width = 144;
  const height = 96;
  const first = (seed * 53 + 44) % 210 + 30;
  const second = (seed * 79 + 68) % 210 + 30;
  const third = (seed * 31 + 102) % 210 + 30;
  const scanlines = Buffer.alloc(height * (1 + width * 4));
  for (let y = 0; y < height; y += 1) {
    const rowStart = y * (1 + width * 4);
    scanlines[rowStart] = 0;
    for (let x = 0; x < width; x += 1) {
      const offset = rowStart + 1 + x * 4;
      const band = Math.floor(x / 18) % 3;
      const shade = (x * 2 + y * 3 + seed * 7) % 64;
      const base = band === 0 ? first : band === 1 ? second : third;
      scanlines[offset] = Math.min(255, base + shade);
      scanlines[offset + 1] = Math.min(255, (band === 0 ? second : band === 1 ? third : first) + shade);
      scanlines[offset + 2] = Math.min(255, (band === 0 ? third : band === 1 ? first : second) + shade);
      scanlines[offset + 3] = 255;
    }
  }
  const chunk = (type, data) => {
    const typeBytes = Buffer.from(type, "ascii");
    const length = Buffer.alloc(4);
    length.writeUInt32BE(data.length, 0);
    const crcInput = Buffer.concat([typeBytes, data]);
    const crc = Buffer.alloc(4);
    crc.writeUInt32BE(crc32(crcInput), 0);
    return Buffer.concat([length, crcInput, crc]);
  };
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header[8] = 8;
  header[9] = 6;
  header[10] = 0;
  header[11] = 0;
  header[12] = 0;
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk("IHDR", header),
    chunk("IDAT", zlib.deflateSync(scanlines)),
    chunk("IEND", Buffer.alloc(0)),
  ]);
}

function crc32(bytes) {
  let crc = 0xffffffff;
  for (const byte of bytes) {
    crc ^= byte;
    for (let bit = 0; bit < 8; bit += 1) crc = (crc >>> 1) ^ ((crc & 1) ? 0xedb88320 : 0);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function makeDeviceBundle(userId, deviceId, label) {
  const agreement = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const signing = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const agreementPublic = agreement.publicKey.export({ format: "der", type: "spki" });
  const signingPublic = signing.publicKey.export({ format: "der", type: "spki" });
  const prefix = Buffer.from(`chatapp-v1|device-bundle|${deviceId}|1|`, "utf8");
  const payload = Buffer.concat([
    prefix,
    int32(agreementPublic.length), agreementPublic,
    int32(signingPublic.length), signingPublic,
  ]);
  const signature = crypto.sign("sha256", payload, signing.privateKey);
  if (!crypto.verify("sha256", payload, signing.publicKey, signature)) {
    throw new Error("Generated device signature verification failed.");
  }
  return {
    id: deviceId,
    user_id: userId,
    label,
    agreement_public_key: agreementPublic,
    signing_public_key: signingPublic,
    public_key_signature: signature,
    fingerprint: crypto.createHash("sha256")
      .update(Buffer.concat([agreementPublic, signingPublic]))
      .digest("base64url"),
    key_version: 1,
    agreementPrivateKeyForRoundTripOnly: agreement.privateKey,
  };
}

function localDatabaseConfig(env) {
  if (env.POSTGRES_DB !== "chatapp") throw new Error("Local seed guard: POSTGRES_DB must be chatapp.");
  if (String(env.POSTGRES_HOST_PORT || "5434") !== "5434") {
    throw new Error("Local seed guard: POSTGRES_HOST_PORT must be 5434.");
  }
  if (env.CHATAPP_PROFILE && env.CHATAPP_PROFILE !== "local") {
    throw new Error("Local seed guard: CHATAPP_PROFILE must be local when set.");
  }
  const rawUrl = env.CHATAPP_DB_URL || "jdbc:postgresql://localhost:5434/chatapp";
  const url = new URL(rawUrl.startsWith("jdbc:") ? rawUrl.slice(5) : rawUrl);
  const host = url.hostname.toLowerCase();
  const database = decodeURIComponent(url.pathname.replace(/^\//, ""));
  if (!["localhost", "127.0.0.1", "::1"].includes(host) || Number(url.port || 5432) !== 5434 || database !== "chatapp") {
    throw new Error("Local seed guard: only localhost:5434/chatapp is allowed.");
  }
  url.username ||= env.CHATAPP_DB_USERNAME || env.POSTGRES_USER;
  url.password ||= env.CHATAPP_DB_PASSWORD || env.POSTGRES_PASSWORD;
  if (!url.username || !url.password) throw new Error("Local seed guard: database credentials are missing from backend/.env.");
  return url.toString();
}

function makeDemoAccount(index) {
  const number = String(index + 1).padStart(3, "0");
  return {
    id: stableUuid(`${SEED_TAG}:user:${number}`),
    email: `ui.demo.${number}@chatapp.test`,
    handle: `ui411_${number}`,
    displayName: DEMO_NAMES[index],
    number,
  };
}

async function ensureDemoAccount(client, account, passwordHash, counters) {
  const existing = await client.query(
    "SELECT id, email, handle, display_name, account_status FROM user_accounts WHERE id = $1 OR email = $2 OR handle = $3",
    [account.id, account.email, account.handle],
  );
  let user;
  if (existing.rowCount) {
    if (existing.rowCount !== 1) throw new Error(`Fixture identity collision for ${account.handle}.`);
    user = existing.rows[0];
    if (user.id !== account.id || user.email !== account.email || user.handle !== account.handle ||
        user.account_status !== "ACTIVE") {
      throw new Error(`Fixture identity mismatch for ${account.handle}; no existing account was changed.`);
    }
  } else {
    const inserted = await client.query(
      "INSERT INTO user_accounts (id, email, handle, display_name, password_hash, account_status, created_at, updated_at) " +
      "VALUES ($1, $2, $3, $4, $5, 'ACTIVE', now() - ($6::int * interval '1 day'), now()) RETURNING id, email, handle, display_name, account_status",
      [account.id, account.email, account.handle, account.displayName, passwordHash, Number(account.number) % 30],
    );
    user = inserted.rows[0];
    counters.accounts += 1;
  }
  const activeDevices = await client.query(
    "SELECT id, user_id, label, agreement_public_key, signing_public_key, public_key_signature, fingerprint, key_version " +
    "FROM devices WHERE user_id = $1 AND device_status = 'ACTIVE' ORDER BY id",
    [account.id],
  );
  if (activeDevices.rowCount) return { ...user, devices: activeDevices.rows };

  const deviceId = stableUuid(`${SEED_TAG}:device:${account.number}:1`);
  const bundle = makeDeviceBundle(account.id, deviceId, DEVICE_LABELS[indexOfNumber(account.number) % DEVICE_LABELS.length]);
  const location = CITIES[indexOfNumber(account.number) % CITIES.length];
  await client.query(
    "INSERT INTO devices (id, user_id, label, agreement_public_key, signing_public_key, public_key_signature, " +
    "fingerprint, key_version, device_status, created_at, last_seen_at, location_city, location_country) " +
    "VALUES ($1, $2, $3, $4, $5, $6, $7, $8, 'ACTIVE', now(), now(), $9, 'Việt Nam')",
    [deviceId, account.id, bundle.label, bundle.agreement_public_key, bundle.signing_public_key,
      bundle.public_key_signature, bundle.fingerprint, 1, location],
  );
  counters.devices += 1;
  return { ...user, devices: [{ ...bundle, agreementPrivateKeyForRoundTripOnly: undefined }] };
}

function indexOfNumber(number) {
  return Number(number) - 1;
}

async function ensureFriendship(client, target, peer, status, requestedBy, createdAt, counters) {
  const [low, high] = [target.id, peer.id].sort();
  const id = stableUuid(`${SEED_TAG}:friendship:${low}:${high}`);
  const existing = await client.query(
    "SELECT id, requested_by_user_id, friendship_status FROM friendships WHERE user_low_id = $1 AND user_high_id = $2",
    [low, high],
  );
  if (existing.rowCount) {
    const row = existing.rows[0];
    if (row.friendship_status !== status || row.requested_by_user_id !== requestedBy) {
      throw new Error(`Friendship already exists with a different state for ${peer.handle}; it was not changed.`);
    }
    return;
  }
  await client.query(
    "INSERT INTO friendships (id, user_low_id, user_high_id, requested_by_user_id, friendship_status, created_at, updated_at) " +
    "VALUES ($1, $2, $3, $4, $5, $6, $6)",
    [id, low, high, requestedBy, status, createdAt],
  );
  counters.friendships += 1;
}

async function createConversation(client, target, peerUsers, kind, title, devicesByUser, createdAt, counters) {
  const memberUsers = [target, ...peerUsers];
  const userIds = memberUsers.map((member) => member.id);
  const allDevices = userIds.flatMap((userId) => devicesByUser.get(userId) || []);
  const targetDeviceIds = new Set((devicesByUser.get(target.id) || []).map((device) => String(device.id).toLowerCase()));
  if (allDevices.length === 0 || userIds.some((userId) => !(devicesByUser.get(userId) || []).length)) {
    throw new Error(`An active device is missing for ${title || peerUsers[0].display_name}.`);
  }
  let directPair = null;
  if (kind === "DIRECT") {
    directPair = [target.id, peerUsers[0].id].sort();
    const existingPair = await client.query(
      "SELECT id FROM conversations WHERE conversation_type = 'DIRECT' AND direct_user_low_id = $1 AND direct_user_high_id = $2",
      directPair,
    );
    if (existingPair.rowCount) {
      const existingId = String(existingPair.rows[0].id).toLowerCase();
      const existingMessages = await client.query(
        "SELECT id FROM encrypted_messages WHERE conversation_id = $1 ORDER BY sequence_number",
        [existingId],
      );
      const expectedMessageIds = Array.from({ length: MESSAGES_PER_CONVERSATION }, (_, index) =>
        stableUuid(`${SEED_TAG}:message:${existingId}:${index}`));
      if (existingMessages.rowCount === MESSAGES_PER_CONVERSATION && existingMessages.rows.every(
        (message, index) => String(message.id).toLowerCase() === expectedMessageIds[index],
      )) return null;
      throw new Error(`A direct conversation already exists for ${peerUsers[0].handle}; fixture creation stopped.`);
    }
    // Keep an existing direct chat untouched. If the local DB was reset but a device kept its
    // encrypted key cache, a fresh conversation ID prevents a newly generated root key from
    // colliding with that device's old (conversation ID, membership version) cache entry.
  }
  const id = crypto.randomUUID();
  const existingById = await client.query("SELECT id FROM conversations WHERE id = $1", [id]);
  if (existingById.rowCount) throw new Error("A generated conversation ID already exists.");

  const mostRecentAt = new Date(Date.now() - counters.conversations * 60 * 1000);
  if (kind === "DIRECT") {
    const [low, high] = directPair;
    await client.query(
      "INSERT INTO conversations (id, conversation_type, owner_user_id, direct_user_low_id, direct_user_high_id, " +
      "membership_version, next_sequence, created_at, updated_at) VALUES ($1, 'DIRECT', $2, $3, $4, 1, 1, $5, $5)",
      [id, target.id, low, high, createdAt],
    );
  } else {
    const existingTitle = await client.query(
      "SELECT id FROM conversations WHERE conversation_type = 'GROUP' AND owner_user_id = $1 AND title = $2",
      [target.id, title],
    );
    if (existingTitle.rowCount) {
      const existingId = String(existingTitle.rows[0].id).toLowerCase();
      const existingMessages = await client.query(
        "SELECT id FROM encrypted_messages WHERE conversation_id = $1 ORDER BY sequence_number",
        [existingId],
      );
      const expectedMessageIds = Array.from({ length: MESSAGES_PER_CONVERSATION }, (_, index) =>
        stableUuid(`${SEED_TAG}:message:${existingId}:${index}`));
      if (existingMessages.rowCount === MESSAGES_PER_CONVERSATION && existingMessages.rows.every(
        (message, index) => String(message.id).toLowerCase() === expectedMessageIds[index],
      )) return null;
      throw new Error(`A group named ${title} already exists outside this seed; fixture creation stopped.`);
    }
    await client.query(
      "INSERT INTO conversations (id, conversation_type, title, owner_user_id, membership_version, next_sequence, created_at, updated_at) " +
      "VALUES ($1, 'GROUP', $2, $3, 1, 1, $4, $4)",
      [id, title, target.id, createdAt],
    );
  }

  for (let index = 0; index < memberUsers.length; index += 1) {
    const member = memberUsers[index];
    await client.query(
      "INSERT INTO conversation_members (conversation_id, user_id, member_role, member_status, joined_membership_version, created_at, updated_at) " +
      "VALUES ($1, $2, $3, 'ACTIVE', 1, $4, $4)",
      [id, member.id, index === 0 ? "OWNER" : "MEMBER", createdAt],
    );
  }

  const epochId = stableUuid(`${SEED_TAG}:epoch:${id}:1`);
  const rootKey = crypto.randomBytes(32);
  const senderDeviceId = String((devicesByUser.get(target.id) || [])[0].id).toLowerCase();
  await client.query(
    "INSERT INTO conversation_key_epochs (conversation_id, membership_version, epoch_id, created_by_device_id, created_at) " +
    "VALUES ($1, 1, $2, $3, $4)",
    [id, epochId, senderDeviceId, createdAt],
  );
  for (const device of allDevices) {
    const envelope = createEnvelope(rootKey, "conversation", id, epochId, senderDeviceId, 1, device);
    await client.query(
      "INSERT INTO conversation_key_envelopes (conversation_id, membership_version, recipient_device_id, sender_device_id, " +
      "ephemeral_public_key, hkdf_salt, nonce, encrypted_conversation_key, created_at) " +
      "VALUES ($1, 1, $2, $3, $4, $5, $6, $7, $8)",
      [id, envelope.recipient_device_id, senderDeviceId, envelope.ephemeral_public_key, envelope.hkdf_salt,
        envelope.nonce, envelope.encrypted_content_key, createdAt],
    );
    // Only the real Pixel client can confirm that it unwrapped and persisted its key.
    // Synthetic demo peers have no running client, so their ACKs are seeded here.
    if (!targetDeviceIds.has(envelope.recipient_device_id)) {
      await client.query(
        "INSERT INTO conversation_key_acks (conversation_id, membership_version, device_id, acknowledged_at) VALUES ($1, 1, $2, $3)",
        [id, envelope.recipient_device_id, createdAt],
      );
    }
  }

  const conversation = {
    id,
    kind,
    title,
    members: memberUsers,
    devicesByUser,
    rootKey,
    senderDeviceId,
    createdAt,
    mostRecentAt,
    conversationOrdinal: counters.conversations,
  };
  counters.conversations += 1;
  return conversation;
}

function attachmentContent(index, image) {
  if (image) return { name: `Anh_demo_${String(index + 1).padStart(2, "0")}.png`, mimeType: "image/png", bytes: makePng(index + 1) };
  const name = `Tai_lieu_demo_${String(index + 1).padStart(2, "0")}.txt`;
  const text = [
    "Tài liệu thử nghiệm giao diện ChatApp",
    `Mã tài liệu: ${String(index + 1).padStart(2, "0")}`,
    "Nội dung mẫu được mã hóa đầu cuối trước khi lưu.",
    "Không chứa dữ liệu cá nhân thật.",
  ].join("\n");
  return { name, mimeType: "text/plain", bytes: Buffer.from(text, "utf8") };
}

async function storeAttachment(client, storageRoot, conversation, attachment, createdAt, counters, createdFiles) {
  const attachmentId = attachment.id;
  const fileKey = deriveFileKey(conversation.rootKey, conversation.id, attachmentId, 1);
  const nonce = crypto.randomBytes(12);
  const aad = Buffer.from(`chatapp-v1|attachment-chunk|${attachmentId}|1|0`, "utf8");
  const encrypted = aesGcmEncrypt(fileKey, nonce, aad, attachment.bytes);
  fileKey.fill(0);
  const wireChunk = Buffer.concat([nonce, encrypted]);
  const roundTrip = aesGcmDecrypt(
    deriveFileKey(conversation.rootKey, conversation.id, attachmentId, 1),
    nonce,
    aad,
    encrypted,
  );
  if (!roundTrip.equals(attachment.bytes)) throw new Error(`Attachment encryption check failed for ${attachment.name}.`);
  roundTrip.fill(0);
  const digest = crypto.createHash("sha256").update(wireChunk).digest();
  const relativePath = path.posix.join("attachments", attachmentId, "0.bin");
  const absolutePath = path.resolve(storageRoot, relativePath);
  if (!absolutePath.startsWith(storageRoot + path.sep)) throw new Error("Attachment path escaped the local storage root.");
  await fs.mkdir(path.dirname(absolutePath), { recursive: true });
  await fs.writeFile(absolutePath, wireChunk, { flag: "wx" });
  createdFiles.push(absolutePath);

  await client.query(
    "INSERT INTO attachments (id, conversation_id, uploader_device_id, membership_version, expected_size, expected_chunk_count, " +
    "ciphertext_sha256, attachment_status, received_size, protocol_version, created_at, finalized_at) " +
    "VALUES ($1, $2, $3, 1, $4, 1, $5, 'READY', $4, 2, $6, $6)",
    [attachmentId, conversation.id, attachment.senderDeviceId, wireChunk.length, digest, createdAt],
  );
  await client.query(
    "INSERT INTO attachment_chunks (attachment_id, chunk_index, chunk_size, ciphertext_sha256, relative_path, created_at) " +
    "VALUES ($1, 0, $2, $3, $4, $5)",
    [attachmentId, wireChunk.length, digest, relativePath, createdAt],
  );
  counters.attachments += 1;
  if (attachment.mimeType === "image/png") counters.images += 1;
  else counters.files += 1;
  wireChunk.fill(0);
  encrypted.fill(0);
  nonce.fill(0);
  attachment.bytes.fill(0);
}

async function addConversationMessages(client, storageRoot, conversation, target, counters, createdFiles) {
  const peerUsers = conversation.members.filter((member) => member.id !== target.id);
  const attachmentIndexes = conversation.kind === "DIRECT"
    ? new Map([[17, true], [42, false]])
    : new Map([[2, true], [5, false]]);
  for (let index = 0; index < MESSAGES_PER_CONVERSATION; index += 1) {
    let sender;
    if (conversation.kind === "DIRECT") {
      sender = index === MESSAGES_PER_CONVERSATION - 1 || index % 2 === 0 ? peerUsers[0] : target;
    } else if (index === MESSAGES_PER_CONVERSATION - 1) {
      sender = peerUsers[(conversation.conversationOrdinal + 2) % peerUsers.length];
    } else if (index % 4 === 0) {
      sender = target;
    } else {
      sender = peerUsers[(index + conversation.conversationOrdinal) % peerUsers.length];
    }
    const senderDevices = conversation.devicesByUser.get(sender.id) || [];
    if (!senderDevices.length) throw new Error(`No sender device is available for ${sender.handle}.`);
    const senderDeviceId = String(senderDevices[0].id).toLowerCase();
    const messageId = stableUuid(`${SEED_TAG}:message:${conversation.id}:${index}`);
    const clientMessageId = stableUuid(`${SEED_TAG}:client-message:${conversation.id}:${index}`);
    const createdAt = new Date(conversation.mostRecentAt.getTime() - (MESSAGES_PER_CONVERSATION - index - 1) * 24 * 60 * 60 * 1000);
    const attachmentImage = attachmentIndexes.get(index);
    let packetKind = "TEXT";
    let plaintext;
    const attachmentIds = [];
    if (attachmentImage !== undefined) {
      packetKind = "ATTACHMENT";
      const fixtureIndex = counters.attachmentSequence++;
      const details = attachmentContent(fixtureIndex, attachmentImage);
      const attachmentId = stableUuid(`${SEED_TAG}:attachment:${conversation.id}:${index}`);
      const metadata = {
        kind: "attachment",
        files: [{
          attachmentId,
          name: details.name,
          mimeType: details.mimeType,
          originalSize: details.bytes.length,
        }],
      };
      plaintext = JSON.stringify(metadata);
      await storeAttachment(client, storageRoot, conversation, {
        id: attachmentId,
        senderDeviceId,
        name: details.name,
        mimeType: details.mimeType,
        bytes: details.bytes,
      }, createdAt, counters, createdFiles);
      attachmentIds.push(attachmentId);
    } else if (conversation.kind === "GROUP") {
      const text = sender.id === target.id
        ? OWN_TEXTS[index % OWN_TEXTS.length]
        : GROUP_TEXTS[index % GROUP_TEXTS.length];
      plaintext = `${String(index + 1).padStart(2, "0")}. ${text}`;
    } else {
      const text = sender.id === target.id
        ? OWN_TEXTS[index % OWN_TEXTS.length]
        : FRIENDLY_TEXTS[index % FRIENDLY_TEXTS.length].replaceAll("{target}", target.display_name);
      plaintext = `${String(index + 1).padStart(2, "0")}. ${text}`;
    }
    const encrypted = createMessage(
      conversation.rootKey,
      conversation.id,
      senderDeviceId,
      clientMessageId,
      1,
      packetKind,
      plaintext,
    );
    await client.query(
      "INSERT INTO encrypted_messages (id, conversation_id, sender_device_id, client_message_id, membership_version, " +
      "sequence_number, protocol_version, packet_kind, nonce, ciphertext, created_at) " +
      "VALUES ($1, $2, $3, $4, 1, $5, 2, $6, $7, $8, $9)",
      [messageId, conversation.id, senderDeviceId, clientMessageId, index + 1, packetKind,
        encrypted.nonce, encrypted.ciphertext, createdAt],
    );
    for (const attachmentId of attachmentIds) {
      await client.query(
        "INSERT INTO message_attachments (message_id, attachment_id) VALUES ($1, $2)",
        [messageId, attachmentId],
      );
    }
    encrypted.nonce.fill(0);
    encrypted.ciphertext.fill(0);
    counters.messages += 1;
    if (packetKind === "TEXT") counters.textMessages += 1;
    else counters.attachmentMessages += 1;
  }
  await client.query(
    "UPDATE conversations SET next_sequence = $1, updated_at = $2 WHERE id = $3",
    [MESSAGES_PER_CONVERSATION + 1, conversation.mostRecentAt, conversation.id],
  );
  conversation.rootKey.fill(0);
}

async function main() {
  const targetEmail = (process.argv[2] || TARGET_EMAIL).trim().toLowerCase();
  if (!SUPPORTED_TARGET_EMAILS.has(targetEmail)) {
    throw new Error("Local seed guard: target email must be tranhoang411543@gmail.com or wallnutz1313@gmail.com.");
  }
  const envPath = path.join(BACKEND_ROOT, ".env");
  const env = dotenv.parse(await fs.readFile(envPath, "utf8"));
  const connectionString = localDatabaseConfig(env);
  const storageRoot = path.resolve(BACKEND_ROOT, env.CHATAPP_STORAGE_ROOT || "storage");
  if (!storageRoot.startsWith(BACKEND_ROOT + path.sep)) {
    throw new Error("Local seed guard: attachment storage must remain inside backend/.");
  }
  const pool = new Pool({ connectionString, max: 1, connectionTimeoutMillis: 5000 });
  const counters = {
    accounts: 0,
    devices: 0,
    friendships: 0,
    conversations: 0,
    messages: 0,
    textMessages: 0,
    attachmentMessages: 0,
    attachments: 0,
    images: 0,
    files: 0,
    attachmentSequence: 0,
  };
  const createdFiles = [];
  const client = await pool.connect();
  let transactionOpen = false;
  try {
    const database = await client.query("SELECT current_database() AS name");
    if (database.rows[0]?.name !== "chatapp") throw new Error("Local seed guard: connected database is not chatapp.");
    await client.query("BEGIN");
    transactionOpen = true;
    await client.query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", [SEED_TAG]);

    const targetResult = await client.query(
      "SELECT id, email, handle, display_name, account_status FROM user_accounts WHERE lower(email) = lower($1) FOR UPDATE",
      [targetEmail],
    );
    if (targetResult.rowCount !== 1 || targetResult.rows[0].account_status !== "ACTIVE") {
      throw new Error("The selected account must exist exactly once and be active in the local database.");
    }
    const target = targetResult.rows[0];
    const targetDevicesResult = await client.query(
      "SELECT id, user_id, label, agreement_public_key, signing_public_key, public_key_signature, fingerprint, key_version " +
      "FROM devices WHERE user_id = $1 AND device_status = 'ACTIVE' ORDER BY id",
      [target.id],
    );
    if (!targetDevicesResult.rowCount) throw new Error("The selected account needs an active device before UI fixtures can be seeded.");

    const passwordHash = await argon2.hash(crypto.randomBytes(32).toString("base64url"), { type: argon2.argon2id });
    const peers = [];
    const devicesByUser = new Map([[target.id, targetDevicesResult.rows]]);
    for (let index = 0; index < ACCOUNT_COUNT; index += 1) {
      const account = makeDemoAccount(index);
      const peer = await ensureDemoAccount(client, account, passwordHash, counters);
      peers.push(peer);
      devicesByUser.set(peer.id, peer.devices);
    }

    const now = Date.now();
    for (let index = 0; index < DIRECT_FRIEND_COUNT; index += 1) {
      await ensureFriendship(
        client, target, peers[index], "ACCEPTED", peers[index].id,
        new Date(now - (DIRECT_FRIEND_COUNT - index) * 24 * 60 * 60 * 1000), counters,
      );
    }
    for (let index = DIRECT_FRIEND_COUNT; index < DIRECT_FRIEND_COUNT + INCOMING_REQUEST_COUNT; index += 1) {
      await ensureFriendship(
        client, target, peers[index], "PENDING", peers[index].id,
        new Date(now - (index - DIRECT_FRIEND_COUNT + 1) * 2 * 60 * 60 * 1000), counters,
      );
    }
    for (let index = DIRECT_FRIEND_COUNT + INCOMING_REQUEST_COUNT; index < ACCOUNT_COUNT; index += 1) {
      await ensureFriendship(
        client, target, peers[index], "PENDING", target.id,
        new Date(now - (index - DIRECT_FRIEND_COUNT - INCOMING_REQUEST_COUNT + 1) * 90 * 60 * 1000), counters,
      );
    }

    const conversations = [];
    for (let index = 0; index < DIRECT_FRIEND_COUNT; index += 1) {
      const peer = peers[index];
      const createdAt = new Date(now - (MESSAGES_PER_CONVERSATION + 10) * 24 * 60 * 60 * 1000 - index * 60 * 1000);
      const conversation = await createConversation(
        client, target, [peer], "DIRECT", null, devicesByUser, createdAt, counters,
      );
      if (conversation) conversations.push(conversation);
    }
    for (const group of GROUPS) {
      const members = group.peerIndexes.map((index) => peers[index]);
      const title = target.email.toLowerCase() === TARGET_EMAIL
        ? group.title
        : group.title.replace("UI 411", `UI ${target.handle}`);
      const createdAt = new Date(now - (MESSAGES_PER_CONVERSATION + 8) * 24 * 60 * 60 * 1000);
      const conversation = await createConversation(
        client, target, members, "GROUP", title, devicesByUser, createdAt, counters,
      );
      if (conversation) conversations.push(conversation);
    }
    for (const conversation of conversations) {
      await addConversationMessages(client, storageRoot, conversation, target, counters, createdFiles);
    }

    await client.query("COMMIT");
    transactionOpen = false;
    createdFiles.length = 0;

    const totals = await client.query(
      "SELECT " +
      "(SELECT count(*) FROM user_accounts WHERE email LIKE 'ui.demo.%@chatapp.test') AS demo_users, " +
      "(SELECT count(*) FROM friendships f JOIN user_accounts u ON u.id = CASE WHEN f.user_low_id = $1 THEN f.user_high_id ELSE f.user_low_id END " +
      " WHERE (f.user_low_id = $1 OR f.user_high_id = $1) AND u.email LIKE 'ui.demo.%@chatapp.test' AND f.friendship_status = 'ACCEPTED') AS accepted_friends, " +
      "(SELECT count(*) FROM friendships f JOIN user_accounts u ON u.id = CASE WHEN f.user_low_id = $1 THEN f.user_high_id ELSE f.user_low_id END " +
      " WHERE (f.user_low_id = $1 OR f.user_high_id = $1) AND u.email LIKE 'ui.demo.%@chatapp.test' AND f.friendship_status = 'PENDING' AND f.requested_by_user_id <> $1) AS incoming_requests, " +
      "(SELECT count(*) FROM friendships f JOIN user_accounts u ON u.id = CASE WHEN f.user_low_id = $1 THEN f.user_high_id ELSE f.user_low_id END " +
      " WHERE (f.user_low_id = $1 OR f.user_high_id = $1) AND u.email LIKE 'ui.demo.%@chatapp.test' AND f.friendship_status = 'PENDING' AND f.requested_by_user_id = $1) AS outgoing_requests",
      [target.id],
    );
    console.log(JSON.stringify({
      status: "seeded",
      database: "chatapp",
      target: target.email,
      added: {
        accounts: counters.accounts,
        devices: counters.devices,
        friendships: counters.friendships,
        conversations: counters.conversations,
        messages: counters.messages,
        textMessages: counters.textMessages,
        attachmentMessages: counters.attachmentMessages,
        attachments: counters.attachments,
        images: counters.images,
        files: counters.files,
      },
      totals: totals.rows[0],
      existingDataPreserved: true,
      privateKeysPersisted: false,
      emailSent: false,
    }, null, 2));
  } catch (error) {
    if (transactionOpen) await client.query("ROLLBACK").catch(() => undefined);
    for (const file of createdFiles) await fs.unlink(file).catch(() => undefined);
    throw error;
  } finally {
    client.release();
    await pool.end();
  }
}

main().catch((error) => {
  const code = error && typeof error.code === "string" ? ` (${error.code})` : "";
  const message = error && typeof error.message === "string" ? error.message : "Unknown seeding error.";
  console.error(`Local UI seed stopped: ${message}${code}`);
  process.exitCode = 1;
});
