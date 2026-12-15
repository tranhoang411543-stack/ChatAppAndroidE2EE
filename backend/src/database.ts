import { Injectable, Logger, OnModuleDestroy, OnModuleInit } from "@nestjs/common";
import { Pool, PoolClient, QueryResult, QueryResultRow } from "pg";
import { readdir, readFile, rm } from "node:fs/promises";
import { resolve, basename, dirname } from "node:path";
import { conflict, mapPostgresConflict } from "./common";
import { stageGroupCutover } from "./group-key-cutover";

const DEFAULT_DATABASE_URL = "jdbc:postgresql://localhost:5434/chatapp";

function connectionString(): string {
  const configuredUrl = process.env.CHATAPP_DB_URL;
  const raw = configuredUrl || DEFAULT_DATABASE_URL;
  const normalized = raw.startsWith("jdbc:") ? raw.slice("jdbc:".length) : raw;
  const url = new URL(normalized);
  if (!configuredUrl) {
    if (process.env.POSTGRES_DB) url.pathname = "/" + process.env.POSTGRES_DB;
    if (process.env.POSTGRES_HOST_PORT) url.port = process.env.POSTGRES_HOST_PORT;
  }
  const username = process.env.CHATAPP_DB_USERNAME || process.env.POSTGRES_USER;
  if (!url.username && username) {
    url.username = username;
  }
  const password = process.env.CHATAPP_DB_PASSWORD || process.env.POSTGRES_PASSWORD;
  if (!url.password && password) url.password = password;
  if (!url.password) {
    throw new Error("Database password is missing. Set CHATAPP_DB_PASSWORD or POSTGRES_PASSWORD.");
  }
  return url.toString();
}

export type SqlClient = Pool | PoolClient;

@Injectable()
export class DatabaseService implements OnModuleInit, OnModuleDestroy {
  private readonly logger = new Logger(DatabaseService.name);
  private readonly pool = new Pool({
    connectionString: connectionString(),
    max: Number(process.env.CHATAPP_DB_POOL_SIZE || 10),
    connectionTimeoutMillis: 5000,
    idleTimeoutMillis: 30000,
    statement_timeout: 15000,
  });
  readonly ready: Promise<void>;

  constructor() {
    this.ready = this.initialize();
  }

  async onModuleInit(): Promise<void> {
    await this.ready;
  }

  async onModuleDestroy(): Promise<void> {
    await this.pool.end();
  }

  async query<T extends QueryResultRow = QueryResultRow>(
    text: string,
    values: unknown[] = [],
  ): Promise<QueryResult<T>> {
    await this.ready;
    return this.pool.query<T>(text, values as never[]);
  }

  async tx<T>(work: (client: PoolClient) => Promise<T>): Promise<T> {
    await this.ready;
    const client = await this.pool.connect();
    try {
      await client.query("BEGIN");
      const value = await work(client);
      await client.query("COMMIT");
      return value;
    } catch (error) {
      await client.query("ROLLBACK").catch(() => undefined);
      return mapPostgresConflict(error);
    } finally {
      client.release();
    }
  }

  private async initialize(): Promise<void> {
    const client = await this.pool.connect();
    try {
      await client.query("SELECT 1");
      await client.query("SELECT pg_advisory_lock($1, $2)", [77431, 9081]);
      try {
        await this.applyMigrations(client);
        await this.cleanDemoAttachmentStorageAfterReset(client);
      } finally {
        await client.query("SELECT pg_advisory_unlock($1, $2)", [77431, 9081]);
      }
      this.logger.log("PostgreSQL connected and Flyway-compatible migrations are current.");
    } finally {
      client.release();
    }
  }

  private async applyMigrations(client: PoolClient): Promise<void> {
    await client.query(
      "CREATE TABLE IF NOT EXISTS flyway_schema_history (" +
      "installed_rank INTEGER NOT NULL, version VARCHAR(50), description VARCHAR(200) NOT NULL, " +
      "type VARCHAR(20) NOT NULL, script VARCHAR(1000) NOT NULL, checksum INTEGER, " +
      "installed_by VARCHAR(100) NOT NULL, installed_on TIMESTAMP NOT NULL DEFAULT now(), " +
      "execution_time INTEGER NOT NULL, success BOOLEAN NOT NULL, " +
      "CONSTRAINT flyway_schema_history_pk PRIMARY KEY (installed_rank))",
    );
    await client.query(
      "CREATE INDEX IF NOT EXISTS flyway_schema_history_s_idx ON flyway_schema_history (success)",
    );
    const migrationDirectory = resolve(process.cwd(), "src", "main", "resources", "db", "migration");
    const names = (await readdir(migrationDirectory))
      .filter((name) => /^V[0-9]+__.+\.sql$/.test(name))
      .sort((a, b) => Number(a.slice(1).split("__")[0]) - Number(b.slice(1).split("__")[0]));

    for (const name of names) {
      const version = name.slice(1).split("__")[0];
      const existing = await client.query<{ success: boolean }>(
        "SELECT success FROM flyway_schema_history WHERE version = $1 AND type = 'SQL' LIMIT 1",
        [version],
      );
      if (existing.rowCount) {
        if (!existing.rows[0].success) {
          throw new Error("A previously failed database migration must be repaired before startup.");
        }
        continue;
      }

      const source = await readFile(resolve(migrationDirectory, name), "utf8");
      const startedAt = Date.now();
      await client.query("BEGIN");
      try {
        if (version === "24" && process.env.CHATAPP_UNIFIED_CHAT_CUTOVER !== "confirmed") {
          const data = await client.query<{ has_chat_data: boolean }>(
            "SELECT EXISTS(SELECT 1 FROM encrypted_messages) OR EXISTS(SELECT 1 FROM attachments) " +
            "OR EXISTS(SELECT 1 FROM conversation_key_epochs) OR EXISTS(SELECT 1 FROM device_switch_requests " +
            "WHERE status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY')) AS has_chat_data",
          );
          if (data.rows[0]?.has_chat_data) {
            throw new Error("Back up PostgreSQL and encrypted attachment storage before setting CHATAPP_UNIFIED_CHAT_CUTOVER=confirmed.");
          }
        }
        if (version === "25") {
          const { rows: [state] } = await client.query<{ has_chat_data: boolean }>(
            "SELECT EXISTS(SELECT 1 FROM encrypted_messages) OR EXISTS(SELECT 1 FROM attachments) " +
            "OR EXISTS(SELECT 1 FROM conversation_key_epochs) OR EXISTS(SELECT 1 FROM device_switch_requests " +
            "WHERE status IN ('WAITING_SOURCE_APPROVAL','TRANSFERRING_KEYS','KEYS_READY')) AS has_chat_data",
          );
          if (state.has_chat_data && process.env.CHATAPP_SINGLE_GROUP_KEY_CUTOVER !== "confirmed") {
            throw new Error("Back up PostgreSQL and attachment storage before confirming CHATAPP_SINGLE_GROUP_KEY_CUTOVER.");
          }
          if (process.env.CHATAPP_GROUP_CUTOVER_ENVELOPES) {
            await stageGroupCutover(client, await readFile(process.env.CHATAPP_GROUP_CUTOVER_ENVELOPES, "utf8"));
          }
        }
        await client.query(source);
        const maxRank = await client.query<{ rank: number | null }>(
          "SELECT COALESCE(MAX(installed_rank), 0) AS rank FROM flyway_schema_history",
        );
        await client.query(
          "INSERT INTO flyway_schema_history " +
          "(installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) " +
          "VALUES ($1, $2, $3, 'SQL', $4, $5, current_user, $6, true)",
          [
            Number(maxRank.rows[0].rank) + 1,
            version,
            name.slice(name.indexOf("__") + 2, -4).replace(/_/g, " "),
            basename(name),
            this.flywayChecksum(source),
            Math.max(0, Date.now() - startedAt),
          ],
        );
        await client.query("COMMIT");
      } catch (error) {
        await client.query("ROLLBACK").catch(() => undefined);
        throw error;
      }
    }
  }

  private async cleanDemoAttachmentStorageAfterReset(client: PoolClient): Promise<void> {
    const resetMigration = await client.query(
      "SELECT 1 FROM flyway_schema_history WHERE version = '10' AND type = 'SQL' AND success = true LIMIT 1",
    );
    if (!resetMigration.rowCount) return;

    await client.query(
      "CREATE TABLE IF NOT EXISTS backend_maintenance_actions (" +
      "action_key VARCHAR(120) PRIMARY KEY, completed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP)",
    );
    const actionKey = "demo_account_reset_attachment_storage_v10";
    const completed = await client.query(
      "SELECT 1 FROM backend_maintenance_actions WHERE action_key = $1 LIMIT 1",
      [actionKey],
    );
    if (completed.rowCount) return;
    for (const table of [
      "chat_before_unified_encryption.attachment_chunks",
      "chat_before_single_group_key.attachment_chunks",
    ]) {
      const archive = await client.query("SELECT to_regclass($1) AS archive", [table]);
      if (!archive.rows[0]?.archive) continue;
      const preserved = await client.query(`SELECT 1 FROM ${table} LIMIT 1`);
      if (preserved.rowCount) return;
    }

    const storageRoot = resolve(process.env.CHATAPP_STORAGE_ROOT || "storage");
    const attachmentsRoot = resolve(storageRoot, "attachments");
    if (dirname(attachmentsRoot) !== storageRoot || basename(attachmentsRoot) !== "attachments") {
      throw new Error("Refusing to clear attachment storage outside CHATAPP_STORAGE_ROOT.");
    }
    await rm(attachmentsRoot, { recursive: true, force: true });
    await client.query(
      "INSERT INTO backend_maintenance_actions (action_key) VALUES ($1) ON CONFLICT (action_key) DO NOTHING",
      [actionKey],
    );
    this.logger.warn("Removed encrypted attachment files for the requested demo account reset.");
  }

  private flywayChecksum(source: string): number {
    let crc = 0xffffffff;
    const checksumInput = source.replace(/^\uFEFF/, "").replace(/\r\n|\r|\n/g, "");
    const bytes = Buffer.from(checksumInput, "utf8");
    for (const byte of bytes) {
      crc ^= byte;
      for (let bit = 0; bit < 8; bit++) {
        crc = (crc >>> 1) ^ ((crc & 1) ? 0xedb88320 : 0);
      }
    }
    const unsigned = (crc ^ 0xffffffff) >>> 0;
    return unsigned > 0x7fffffff ? unsigned - 0x100000000 : unsigned;
  }
}
