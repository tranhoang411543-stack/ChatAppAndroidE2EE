import { Injectable, Logger, OnModuleDestroy, OnModuleInit } from "@nestjs/common";
import { Pool, PoolClient, QueryResult, QueryResultRow } from "pg";
import { readdir, readFile } from "node:fs/promises";
import { resolve, basename } from "node:path";
import { conflict, mapPostgresConflict } from "./common";

const DEFAULT_DATABASE_URL = "jdbc:postgresql://localhost:5434/chatapp";

function connectionString(): string {
  const raw = process.env.CHATAPP_DB_URL || DEFAULT_DATABASE_URL;
  const normalized = raw.startsWith("jdbc:") ? raw.slice("jdbc:".length) : raw;
  const url = new URL(normalized);
  if (!url.username && process.env.CHATAPP_DB_USERNAME) {
    url.username = process.env.CHATAPP_DB_USERNAME;
  }
  if (!url.password && process.env.CHATAPP_DB_PASSWORD) {
    url.password = process.env.CHATAPP_DB_PASSWORD;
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
