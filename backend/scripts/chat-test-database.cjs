"use strict";

const fs = require("node:fs");
const path = require("node:path");
const migrations = path.join(__dirname, "../src/main/resources/db/migration");

function isolatedDatabaseConfig() {
  const override = process.env.CHATAPP_SEED_TEST_DATABASE_URL;
  if (!override) return undefined;
  const url = new URL(override);
  if (!["127.0.0.1", "localhost", "[::1]"].includes(url.hostname)
      || Number(url.port || 5432) === 5434 || !/^[/]chatapp_seed_test_[0-9a-f]{16}$/.test(url.pathname)) {
    throw Error("The isolated test database URL is not permitted.");
  }
  return { connectionString: url.toString(), connectionTimeoutMillis: 5000 };
}

function chatMigrations() {
  return fs.readdirSync(migrations).filter(name => /^V[0-9]+__.*[.]sql$/.test(name))
    .sort((a, b) => Number(a.match(/[0-9]+/)[0]) - Number(b.match(/[0-9]+/)[0]));
}

async function applyChatMigration(client, file, archiveSchema) {
  let sql = fs.readFileSync(path.join(migrations, file), "utf8");
  if (archiveSchema) {
    if (!/^[a-z0-9_]+$/.test(archiveSchema)) throw Error("Invalid test archive schema.");
    sql = sql.replaceAll("chat_before_unified_encryption", archiveSchema)
      .replaceAll("chat_before_single_group_key", archiveSchema + "_single");
  }
  await client.query(sql);
}

module.exports = { isolatedDatabaseConfig, chatMigrations, applyChatMigration };
