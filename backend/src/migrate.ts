import { readdir, readFile } from "node:fs/promises";
import path from "node:path";
import { pool } from "./db";

const sqlDir = path.resolve(__dirname, "..", "sql");

async function migrate(): Promise<void> {
  const files = (await readdir(sqlDir))
    .filter((file) => file.endsWith(".sql"))
    .sort();

  if (files.length === 0) {
    console.log(`No .sql files found in ${sqlDir}`);
    return;
  }

  const client = await pool.connect();
  try {
    for (const file of files) {
      const sql = await readFile(path.join(sqlDir, file), "utf8");
      console.log(`Running ${file}...`);
      try {
        await client.query("BEGIN");
        await client.query(sql);
        await client.query("COMMIT");
      } catch (err) {
        await client.query("ROLLBACK");
        throw new Error(`Migration ${file} failed: ${(err as Error).message}`);
      }
    }
    console.log(`Done: ${files.length} file(s) applied.`);
  } finally {
    client.release();
  }
}

migrate()
  .catch((err: unknown) => {
    console.error(err instanceof Error ? err.message : err);
    process.exitCode = 1;
  })
  .finally(() => pool.end());
