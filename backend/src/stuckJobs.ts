import { pool } from "./db";

const CHECK_INTERVAL_MS = 30_000;

/**
 * Jobs claimed more than 2 minutes ago with no result are marked 'unknown'.
 * They are deliberately NOT put back to 'pending': the device may already have
 * sent the SMS, and retrying could send it twice.
 */
export async function markStuckJobs(): Promise<number> {
  const { rowCount } = await pool.query(
    `UPDATE sms_jobs
        SET status = 'unknown',
            result_text = 'No result reported by device',
            updated_at = now()
      WHERE status = 'claimed'
        AND claimed_at < now() - interval '2 minutes'`,
  );
  return rowCount ?? 0;
}

export function startStuckJobSweeper(): NodeJS.Timeout {
  return setInterval(() => {
    markStuckJobs()
      .then((count) => {
        if (count > 0) console.log(`Marked ${count} stuck job(s) as unknown`);
      })
      .catch((err: unknown) => console.error("Stuck job check failed:", err));
  }, CHECK_INTERVAL_MS);
}
