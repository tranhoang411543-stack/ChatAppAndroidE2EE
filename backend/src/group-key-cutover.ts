import { createPublicKey, verify } from "node:crypto";
import type { PoolClient } from "pg";
import { decodeBase64Url } from "./common";
import { groupEnvelopeFields } from "./chat-keys";

const CONTEXT = "chatapp|single-group-key-cutover|";
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

interface SignedGroupEnvelopes {
  payload: string;
  signature: string;
}

interface CutoverGroup {
  conversationId: string;
  keyId: string;
  senderDeviceId: string;
  recipientEnvelopes: Array<{
    recipientDeviceId: string;
    fingerprint: string;
    hkdfSalt: string;
    nonce: string;
    encryptedContentKey: string;
  }>;
}

/** Imports signed ciphertext produced on a device using the new envelope format. */
export async function stageGroupCutover(client: PoolClient, input: string): Promise<void> {
  const manifests = JSON.parse(input.replace(/^\uFEFF/, "")) as SignedGroupEnvelopes[];
  if (!Array.isArray(manifests)) throw new Error("Invalid group cutover manifest.");
  const rows = [];
  for (const manifest of manifests) {
    const bytes = decodeBase64Url(manifest.payload, 64 * 1024, "cutover payload");
    const signature = decodeBase64Url(manifest.signature, 256, "cutover signature");
    const item = JSON.parse(bytes.toString("utf8")) as CutoverGroup;
    if (!UUID.test(item.conversationId) || !UUID.test(item.keyId) || !UUID.test(item.senderDeviceId)
        || !Array.isArray(item.recipientEnvelopes) || !item.recipientEnvelopes.length || item.recipientEnvelopes.length > 100) {
      throw new Error("Invalid group cutover payload.");
    }
    const { rows: [device] } = await client.query<{ signing_public_key: Buffer }>(
      "SELECT signing_public_key FROM devices WHERE id=$1 AND device_status='ACTIVE'", [item.senderDeviceId],
    );
    if (!device || !verify("sha256", Buffer.concat([Buffer.from(CONTEXT), bytes]),
      createPublicKey({ key: device.signing_public_key, format: "der", type: "spki" }), signature)) {
      throw new Error("Invalid group cutover device signature.");
    }
    for (const envelope of item.recipientEnvelopes) {
      if (!UUID.test(envelope.recipientDeviceId) || typeof envelope.fingerprint !== "string"
          || !envelope.fingerprint.length || envelope.fingerprint.length > 128) {
        throw new Error("Invalid group cutover recipient.");
      }
      const [salt, nonce, ciphertext] = groupEnvelopeFields(envelope);
      rows.push({
        conversation_id: item.conversationId, key_id: item.keyId, sender_device_id: item.senderDeviceId,
        recipient_device_id: envelope.recipientDeviceId, recipient_fingerprint: envelope.fingerprint,
        hkdf_salt: salt.toString("hex"), nonce: nonce.toString("hex"), ciphertext: ciphertext.toString("hex"),
      });
    }
  }
  await client.query("SELECT set_config('chatapp.group_cutover_envelopes',$1,true)", [JSON.stringify(rows)]);
}
