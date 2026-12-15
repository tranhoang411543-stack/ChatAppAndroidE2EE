"use strict";

const { Pool } = require("pg");

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

async function main() {
  const [deviceId, ...groups] = process.argv.slice(2);
  if (!UUID.test(deviceId) || groups.some((id) => !UUID.test(id)) || !process.env.CHATAPP_DB_URL) {
    throw new Error("Set CHATAPP_DB_URL and pass a source device ID followed by any group IDs to include.");
  }
  const url = new URL(process.env.CHATAPP_DB_URL.replace(/^jdbc:/, ""));
  if (!url.username && process.env.CHATAPP_DB_USERNAME) url.username = process.env.CHATAPP_DB_USERNAME;
  if (!url.password && process.env.CHATAPP_DB_PASSWORD) url.password = process.env.CHATAPP_DB_PASSWORD;
  const pool = new Pool({ connectionString: url.toString(), connectionTimeoutMillis: 5000 });
  const client = await pool.connect().catch(async () => {
    await pool.end();
    throw new Error("Cannot connect to the pre-cutover database.");
  });
  try {
    await client.query("BEGIN READ ONLY");
    const { rows } = await client.query(
      "WITH selected AS (" +
      "SELECT DISTINCT ON (c.id) c.id, e.key_id FROM conversations c " +
      "JOIN conversation_key_epochs e ON e.conversation_id=c.id AND e.direct_salt IS NULL " +
      "WHERE c.conversation_type='GROUP' AND (cardinality($2::uuid[])=0 OR c.id=ANY($2::uuid[])) " +
      "ORDER BY c.id,(c.active_key_id IS NOT DISTINCT FROM e.key_id) DESC,e.created_at DESC,e.key_id DESC) " +
      "SELECT k.id, k.key_id, d.id AS device_id, d.user_id, d.key_version, d.fingerprint, " +
      "d.agreement_public_key,d.signing_public_key,d.public_key_signature FROM selected k " +
      "JOIN conversation_key_envelopes e ON e.key_id=k.key_id AND e.recipient_device_id=$1 " +
      "JOIN devices source ON source.id=$1 AND source.device_status='ACTIVE' " +
      "JOIN conversation_members s ON s.conversation_id=k.id AND s.user_id=source.user_id AND s.member_status='ACTIVE' " +
      "JOIN conversation_members m ON m.conversation_id=k.id AND m.member_status='ACTIVE' " +
      "LEFT JOIN devices d ON d.user_id=m.user_id AND d.device_status='ACTIVE' ORDER BY k.id,d.id",
      [deviceId, groups],
    );
    if (!rows.length || rows.some((row) => row.device_id == null)) {
      throw new Error("The source needs the selected keys and each active member needs an active device.");
    }
    const manifests = new Map();
    for (const row of rows) {
      if (!manifests.has(row.id)) manifests.set(row.id, { conversationId: row.id, keyId: row.key_id, devices: [] });
      manifests.get(row.id).devices.push({
        deviceId: row.device_id, userId: row.user_id, keyVersion: Number(row.key_version), fingerprint: row.fingerprint,
        agreementPublicKey: row.agreement_public_key.toString("base64url"),
        signingPublicKey: row.signing_public_key.toString("base64url"),
        publicKeySignature: row.public_key_signature.toString("base64url"),
      });
    }
    if (groups.some((id) => !manifests.has(id))) throw new Error("The source is missing one of the requested group keys.");
    await client.query("COMMIT");
    process.stdout.write(JSON.stringify([...manifests.values()], null, 2) + "\n");
  } finally {
    client.release();
    await pool.end();
  }
}

main().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
