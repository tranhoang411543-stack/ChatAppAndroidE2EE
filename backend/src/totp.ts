import {
  createCipheriv,
  createDecipheriv,
  createHmac,
  randomBytes,
  timingSafeEqual,
} from "node:crypto";

const TOTP_KEY_CONTEXT = Buffer.from("ChatAppAndroid/totp-secret/aes-256-gcm/v1", "utf8");
const TOTP_AAD_PREFIX = Buffer.from("ChatAppAndroid/user-totp/v1|", "utf8");
const BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
const STEP_SECONDS = 30;

export interface EncryptedTotpSecret {
  nonce: Buffer;
  ciphertext: Buffer;
}

function isLocalProfile(): boolean {
  return (process.env.CHATAPP_PROFILE || (process.env.NODE_ENV === "production" ? "production" : "local")) === "local";
}

function encryptionKey(): Buffer {
  const configured = process.env.CHATAPP_TOTP_ENCRYPTION_KEY;
  if (configured && /^[A-Za-z0-9_-]{43}$/.test(configured)) {
    const key = Buffer.from(configured, "base64url");
    if (key.length === 32) return key;
  }
  if (!isLocalProfile()) throw new Error("CHATAPP_TOTP_ENCRYPTION_KEY must be a 32-byte base64url value.");
  const pepper = process.env.CHATAPP_VERIFICATION_CODE_PEPPER || "chatapp-local-demo-otp-pepper-not-for-production";
  return createHmac("sha256", Buffer.from(pepper, "utf8")).update(TOTP_KEY_CONTEXT).digest();
}

export function createTotpSecret(): string {
  return encodeBase32(randomBytes(20));
}

export function createTotpProvisioningUri(secret: string, account: string): string {
  const label = "ChatApp:" + account;
  const encodedLabel = encodeURIComponent(label).replace(/%3A/gi, ":");
  const query = new URLSearchParams({
    secret,
    issuer: "ChatApp",
    algorithm: "SHA1",
    digits: "6",
    period: String(STEP_SECONDS),
  });
  return "otpauth://totp/" + encodedLabel + "?" + query.toString();
}

export function encryptTotpSecret(userId: string, secret: string): EncryptedTotpSecret {
  const nonce = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", encryptionKey(), nonce);
  cipher.setAAD(Buffer.concat([TOTP_AAD_PREFIX, Buffer.from(userId, "utf8")]));
  const ciphertext = Buffer.concat([
    cipher.update(secret, "ascii"),
    cipher.final(),
    cipher.getAuthTag(),
  ]);
  return { nonce, ciphertext };
}

export function decryptTotpSecret(userId: string, nonce: Buffer, ciphertext: Buffer): string {
  if (!Buffer.isBuffer(nonce) || nonce.length !== 12 || !Buffer.isBuffer(ciphertext) || ciphertext.length < 32) {
    throw new Error("Stored TOTP credential is invalid.");
  }
  const decipher = createDecipheriv("aes-256-gcm", encryptionKey(), nonce);
  decipher.setAAD(Buffer.concat([TOTP_AAD_PREFIX, Buffer.from(userId, "utf8")]));
  decipher.setAuthTag(ciphertext.subarray(ciphertext.length - 16));
  return Buffer.concat([
    decipher.update(ciphertext.subarray(0, ciphertext.length - 16)),
    decipher.final(),
  ]).toString("ascii");
}

export function verifyTotpCode(secret: string, code: string, now = new Date(), lastAcceptedStep = -1): number | undefined {
  if (!/^[0-9]{6}$/.test(code)) return undefined;
  const key = decodeBase32(secret);
  const currentStep = Math.floor(now.getTime() / (STEP_SECONDS * 1000));
  for (let offset = -1; offset <= 1; offset++) {
    const step = currentStep + offset;
    if (step <= lastAcceptedStep || step < 0) continue;
    const expected = totpForStep(key, step);
    const supplied = Buffer.from(code, "ascii");
    if (timingSafeEqual(expected, supplied)) return step;
  }
  return undefined;
}

function totpForStep(key: Buffer, step: number): Buffer {
  const counter = Buffer.alloc(8);
  counter.writeBigUInt64BE(BigInt(step));
  const digest = createHmac("sha1", key).update(counter).digest();
  const offset = digest[digest.length - 1] & 0x0f;
  const binary = ((digest[offset] & 0x7f) << 24) |
    ((digest[offset + 1] & 0xff) << 16) |
    ((digest[offset + 2] & 0xff) << 8) |
    (digest[offset + 3] & 0xff);
  return Buffer.from(String(binary % 1_000_000).padStart(6, "0"), "ascii");
}

function encodeBase32(value: Buffer): string {
  let bits = 0;
  let buffer = 0;
  let output = "";
  for (const byte of value) {
    buffer = (buffer << 8) | byte;
    bits += 8;
    while (bits >= 5) {
      output += BASE32_ALPHABET[(buffer >>> (bits - 5)) & 31];
      bits -= 5;
    }
  }
  if (bits > 0) output += BASE32_ALPHABET[(buffer << (5 - bits)) & 31];
  return output;
}

function decodeBase32(value: string): Buffer {
  const normalized = value.replace(/=+$/g, "").toUpperCase();
  if (!normalized || !/^[A-Z2-7]+$/.test(normalized)) throw new Error("Stored TOTP secret is invalid.");
  let bits = 0;
  let buffer = 0;
  const output: number[] = [];
  for (const character of normalized) {
    buffer = (buffer << 5) | BASE32_ALPHABET.indexOf(character);
    bits += 5;
    if (bits >= 8) {
      output.push((buffer >>> (bits - 8)) & 0xff);
      bits -= 8;
    }
  }
  return Buffer.from(output);
}
