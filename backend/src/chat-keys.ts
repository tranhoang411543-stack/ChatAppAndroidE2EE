import { randomUUID } from "node:crypto";
import { ArrayMaxSize, ArrayMinSize, IsArray, IsOptional, IsString, IsUUID, Length } from "class-validator";
import { QueryResult, QueryResultRow } from "pg";
import { AuthenticatedActor, badRequest, conflict, decodeExact, forbidden, notFound, unauthorized } from "./common";

export interface ChatSql {
  query<T extends QueryResultRow = QueryResultRow>(sql: string, values?: unknown[]): Promise<QueryResult<T>>;
}

export const CHAT_KEY_NONCE_LIMIT = 2 ** 20;
export const MAX_ATTACHMENT_CHUNKS = 25;
export const GROUP_ENVELOPE_FIELDS = ["recipientDeviceId", "hkdfSalt", "nonce", "encryptedContentKey"] as const;

export class ReserveChatNoncesDto {
  @IsUUID("4") keyId!: string;
  @IsUUID("4") clientMessageId!: string;
  @IsOptional() @IsUUID("4") attachmentId?: string;
  @IsArray() @ArrayMinSize(1) @ArrayMaxSize(MAX_ATTACHMENT_CHUNKS + 1)
  @IsString({ each: true }) @Length(16, 16, { each: true })
  nonces!: string[];
}

export function requireChatFields(body: object, allowed: readonly string[]): void {
  if (Object.keys(body).some((field) => !allowed.includes(field))) {
    throw badRequest("CHAT_UPDATE_REQUIRED", "Hãy cập nhật ứng dụng để sử dụng giao thức chat hiện tại.");
  }
}

export async function lockActiveChatDevice(client: ChatSql, actor: AuthenticatedActor): Promise<void> {
  const result = await client.query(
    "SELECT id FROM devices WHERE id=$1 AND user_id=$2 AND device_status='ACTIVE' FOR SHARE",
    [actor.deviceId, actor.userId],
  );
  if (!result.rowCount) throw unauthorized();
}

export interface WritableChat {
  id: string;
  conversation_type: "DIRECT" | "GROUP";
  conversation_status: string;
  title: string | null;
  owner_user_id: string;
  active_key_id: string | null;
  next_sequence: string;
  group_avatar_id: string | null;
}

export async function lockWritableChat(client: ChatSql, actor: AuthenticatedActor, id: string,
    keyId?: string): Promise<WritableChat> {
  const { rows: [chat] } = await client.query<WritableChat>(
    "SELECT * FROM conversations WHERE id=$1 FOR UPDATE", [id],
  );
  if (!chat) throw notFound("CONVERSATION_NOT_FOUND");
  const membership = await client.query(
    "SELECT 1 FROM conversation_members WHERE conversation_id=$1 AND user_id=$2 AND member_status='ACTIVE'",
    [id, actor.userId],
  );
  if (!membership.rowCount) throw forbidden("CONVERSATION_ACCESS_DENIED");
  if (chat.conversation_status !== "ACTIVE") throw conflict("CONVERSATION_CLOSED", "Cuộc trò chuyện đã đóng.");
  if (chat.conversation_type === "DIRECT") {
    const friends = await client.query(
      "SELECT 1 FROM conversations c JOIN friendships f ON f.user_low_id=c.direct_user_low_id " +
      "AND f.user_high_id=c.direct_user_high_id JOIN conversation_members m ON m.conversation_id=c.id " +
      "AND m.user_id=CASE WHEN c.direct_user_low_id=$2 THEN c.direct_user_high_id ELSE c.direct_user_low_id END " +
      "WHERE c.id=$1 AND f.friendship_status='ACCEPTED' AND m.member_status='ACTIVE' FOR SHARE OF f", [id, actor.userId],
    );
    if (!friends.rowCount) throw forbidden("DIRECT_CONVERSATION_NOT_ACCEPTED_FRIENDS");
  }
  if (keyId !== undefined && chat.active_key_id !== keyId) {
    throw conflict("CHAT_KEY_CHANGED", "Khóa cuộc trò chuyện đã thay đổi. Hãy thử lại.");
  }
  return chat;
}

export async function requireGroupKeyCoverage(client: ChatSql, chat: WritableChat): Promise<void> {
  if (chat.conversation_type !== "GROUP") return;
  const uncovered = await client.query(
    "SELECT 1 FROM conversation_members m LEFT JOIN devices d ON d.user_id=m.user_id AND d.device_status='ACTIVE' " +
    "LEFT JOIN conversation_key_envelopes k ON k.key_id=$2 AND k.recipient_device_id=d.id " +
    "WHERE m.conversation_id=$1 AND m.member_status='ACTIVE' AND k.recipient_device_id IS NULL LIMIT 1",
    [chat.id, chat.active_key_id],
  );
  if (uncovered.rowCount) throw conflict("CONVERSATION_KEYS_NOT_READY", "Khóa nhóm chưa sẵn sàng.");
}

export async function reserveChatNonces(client: ChatSql, actor: AuthenticatedActor, conversationId: string,
    request: ReserveChatNoncesDto): Promise<{ reservationId: string } | null> {
  const keyId = request.keyId.toLowerCase();
  const clientMessageId = request.clientMessageId.toLowerCase();
  const attachmentId = request.attachmentId?.toLowerCase() ?? null;
  const nonces = request.nonces.map((value) => decodeExact(value, 12, "nonce"));
  if (nonces.length !== (attachmentId === null ? 1 : MAX_ATTACHMENT_CHUNKS + 1)) {
    throw badRequest("CHAT_NONCE_COUNT_INVALID", "Số nonce không hợp lệ.");
  }
  if (new Set(nonces.map((nonce) => nonce.toString("hex"))).size !== nonces.length) {
    throw conflict("CHAT_NONCE_REUSED", "Nonce đã được đặt trước.");
  }
  await lockActiveChatDevice(client, actor);
  const chat = await lockWritableChat(client, actor, conversationId, keyId);
  await requireGroupKeyCoverage(client, chat);
  const updated = await client.query(
    "UPDATE conversation_keys SET nonce_count=nonce_count+$2::integer " +
    "WHERE key_id=$1 AND nonce_count <= $3::integer-$2::integer",
    [keyId, nonces.length, CHAT_KEY_NONCE_LIMIT],
  );
  if (!updated.rowCount) {
    if (chat.conversation_type === "GROUP") throw conflict("GROUP_NONCE_LIMIT_REACHED", "Nhóm đã hết hạn mức gửi.");
    await client.query("UPDATE conversations SET active_key_id=NULL WHERE id=$1", [chat.id]);
    return null;
  }
  const reservationId = randomUUID();
  const inserted = await client.query(
    "INSERT INTO chat_nonces(key_id,nonce,reservation_id,device_id,client_message_id,attachment_id,ordinal,expires_at) " +
    "SELECT $1,n.nonce,$2,$3,$4,$5,n.ordinal-1,now()+interval '1 day' " +
    "FROM unnest($6::bytea[]) WITH ORDINALITY n(nonce,ordinal) WHERE true ON CONFLICT (key_id,nonce) DO NOTHING",
    [keyId, reservationId, actor.deviceId, clientMessageId, attachmentId, nonces],
  );
  if (inserted.rowCount !== nonces.length) throw conflict("CHAT_NONCE_REUSED", "Nonce đã được đặt trước.");
  return { reservationId };
}

export async function requireChatNonce(client: ChatSql, actor: AuthenticatedActor, keyId: string, nonce: Buffer,
    messageId: string, attachmentId: string | null, ordinal: number,
    reservationId: string | null): Promise<void> {
  const result = await client.query(
    "SELECT 1 FROM chat_nonces WHERE key_id=$1 AND nonce=$2 AND device_id=$3 AND client_message_id=$4 " +
    "AND attachment_id IS NOT DISTINCT FROM $5::uuid AND ordinal=$6 AND expires_at>now() " +
    "AND ($7::uuid IS NULL OR reservation_id=$7)",
    [keyId, nonce, actor.deviceId, messageId, attachmentId, ordinal, reservationId],
  );
  if (!result.rowCount) throw conflict("CHAT_NONCE_NOT_RESERVED", "Lượt gửi đã hết hạn. Hãy gửi lại nội dung.");
}

export function publicDeviceBundle(row: Record<string, unknown>): Record<string, unknown> {
  return {
    deviceId: row.device_id,
    userId: row.user_id,
    keyVersion: Number(row.key_version),
    fingerprint: row.fingerprint,
    agreementPublicKey: encode(row.agreement_public_key),
    signingPublicKey: encode(row.signing_public_key),
    publicKeySignature: encode(row.public_key_signature),
  };
}

export async function directAccountBundles(client: ChatSql, id: string): Promise<Record<string, unknown>[]> {
  const result = await client.query(
    "SELECT u.id AS user_id,u.account_ecdh_public_key,u.account_ecdh_key_version,u.account_ecdh_signature," +
    "u.account_ecdh_signing_public_key,d.id AS device_id,d.key_version,d.fingerprint," +
    "d.agreement_public_key,d.signing_public_key,d.public_key_signature FROM conversation_members m " +
    "JOIN user_accounts u ON u.id=m.user_id AND u.account_status='ACTIVE' " +
    "JOIN devices d ON d.id=u.account_ecdh_signer_device_id AND d.user_id=u.id " +
    "WHERE m.conversation_id=$1 AND m.member_status='ACTIVE' AND u.account_ecdh_public_key IS NOT NULL ORDER BY u.id",
    [id],
  );
  if (result.rows.length !== 2) {
    throw conflict("DIRECT_ACCOUNT_KEY_UNAVAILABLE", "Hai bên cần đăng nhập để thiết lập khóa tài khoản.");
  }
  return result.rows.map((row) => ({
    ...publicDeviceBundle(row),
    accountPublicKey: encode(row.account_ecdh_public_key),
    accountKeyVersion: Number(row.account_ecdh_key_version),
    accountKeySignature: encode(row.account_ecdh_signature),
    accountKeySigningPublicKey: encode(row.account_ecdh_signing_public_key),
    accountKeySignerDeviceId: row.device_id,
    accountKeySignerDevice: publicDeviceBundle(row),
  }));
}

export function groupEnvelopeFields(envelope: { hkdfSalt: string; nonce: string; encryptedContentKey: string }) {
  return [
    decodeExact(envelope.hkdfSalt, 32, "hkdfSalt"),
    decodeExact(envelope.nonce, 12, "nonce"),
    decodeExact(envelope.encryptedContentKey, 32, "encryptedContentKey"),
  ];
}

export function encode(value: unknown): string {
  return Buffer.from(value as Buffer).toString("base64url");
}
