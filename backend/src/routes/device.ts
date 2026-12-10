import { timingSafeEqual } from "node:crypto";
import { Router, type NextFunction, type Request, type Response } from "express";
import { pool } from "../db";
import { addWaiter, removeWaiter, type JobWaiter } from "../jobWaiters";

export const deviceRouter = Router();

const DEVICE_API_KEY = process.env.DEVICE_API_KEY;
if (!DEVICE_API_KEY) {
  throw new Error("DEVICE_API_KEY is not set (see .env.example)");
}

const LONG_POLL_TIMEOUT_MS = 25_000;
const RECHECK_INTERVAL_MS = 3_000;
const ONLINE_WINDOW_SECONDS = 40;
const MAX_DEVICE_ID_LENGTH = 100;
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

type ResultStatus = "sent" | "delivered" | "failed";

/** Which current statuses each reported status may move from (forward only). */
const ALLOWED_FROM: Record<ResultStatus, string[]> = {
  sent: ["claimed"],
  delivered: ["sent"],
  failed: ["claimed", "sent"],
};

interface ClaimedJob {
  id: string;
  phone: string;
  message: string;
}

// --- Public: device status for the web app (no device key) -----------------

deviceRouter.get("/status", async (_req, res) => {
  const { rows } = await pool.query<{ last_seen: Date | null; online: boolean }>(
    `SELECT max(last_seen) AS last_seen,
            coalesce(max(last_seen) > now() - make_interval(secs => $1), false) AS online
       FROM devices`,
    [ONLINE_WINDOW_SECONDS],
  );
  res.json({ online: rows[0].online, last_seen: rows[0].last_seen });
});

// --- Everything below requires the device key --------------------------------

function keysMatch(provided: string, expected: string): boolean {
  const a = Buffer.from(provided);
  const b = Buffer.from(expected);
  return a.length === b.length && timingSafeEqual(a, b);
}

async function requireDevice(req: Request, res: Response, next: NextFunction) {
  const key = req.get("x-device-key");
  if (!key || !keysMatch(key, DEVICE_API_KEY!)) {
    res.status(401).json({ error: "Invalid or missing device key" });
    return;
  }

  const deviceId = (req.get("x-device-id") ?? "").trim() || "default";
  if (deviceId.length > MAX_DEVICE_ID_LENGTH) {
    res.status(400).json({ error: `x-device-id must be at most ${MAX_DEVICE_ID_LENGTH} characters` });
    return;
  }

  await pool.query(
    `INSERT INTO devices (id, last_seen) VALUES ($1, now())
     ON CONFLICT (id) DO UPDATE SET last_seen = now()`,
    [deviceId],
  );
  next();
}

deviceRouter.use(requireDevice);

// --- GET /api/device/next-job (long polling) ----------------------------------

async function claimNextJob(): Promise<ClaimedJob | null> {
  const { rows } = await pool.query<ClaimedJob>(
    `UPDATE sms_jobs
        SET status = 'claimed', claimed_at = now(), updated_at = now()
      WHERE id = (
            SELECT id FROM sms_jobs
             WHERE status = 'pending'
             ORDER BY created_at
             LIMIT 1
             FOR UPDATE SKIP LOCKED)
      RETURNING id, phone, message`,
  );
  return rows[0] ?? null;
}

/**
 * Undo a claim whose client went away before receiving it. Safe to retry
 * because the device never got the job.
 */
async function releaseJob(id: string): Promise<void> {
  await pool.query(
    `UPDATE sms_jobs
        SET status = 'pending', claimed_at = NULL, updated_at = now()
      WHERE id = $1 AND status = 'claimed'`,
    [id],
  );
}

deviceRouter.get("/next-job", async (_req, res) => {
  let finished = false; // response sent, timed out, or client gone
  let claiming = false;
  let claimAgain = false;

  const waiter: JobWaiter = { wake: () => void tryClaim() };
  let pollTimer: NodeJS.Timeout | undefined;
  let timeoutTimer: NodeJS.Timeout | undefined;

  const finish = () => {
    finished = true;
    clearInterval(pollTimer);
    clearTimeout(timeoutTimer);
    removeWaiter(waiter);
  };

  // 'close' on the response fires when the client disconnects (and after a
  // normal finish, where finish() is then a no-op).
  res.on("close", () => {
    if (!finished) finish();
  });

  /** Returns true if this request has been answered with a job. */
  async function tryClaim(): Promise<boolean> {
    if (finished) return false;
    if (claiming) {
      claimAgain = true; // a wake arrived mid-query: check once more after
      return false;
    }
    claiming = true;
    try {
      do {
        claimAgain = false;
        if (finished) return false;
        const job = await claimNextJob();
        if (job) {
          if (finished) {
            // Client disconnected (or we timed out) while the query ran.
            await releaseJob(job.id);
            return false;
          }
          finish();
          res.json(job);
          return true;
        }
      } while (claimAgain);
      return false;
    } catch (err) {
      console.error("Claiming a job failed:", err);
      return false;
    } finally {
      claiming = false;
    }
  }

  if (await tryClaim() || finished) return;

  addWaiter(waiter);
  pollTimer = setInterval(() => void tryClaim(), RECHECK_INTERVAL_MS);
  timeoutTimer = setTimeout(() => {
    if (finished) return;
    finish();
    res.status(204).end();
  }, LONG_POLL_TIMEOUT_MS);
});

// --- POST /api/device/jobs/:id/result ---------------------------------------

deviceRouter.post("/jobs/:id/result", async (req, res) => {
  const { id } = req.params;
  if (!UUID_PATTERN.test(id)) {
    res.status(400).json({ error: "id must be a valid UUID" });
    return;
  }

  const { status, result_text } = (req.body ?? {}) as Record<string, unknown>;
  if (status !== "sent" && status !== "delivered" && status !== "failed") {
    res.status(400).json({ error: "status must be one of: sent, delivered, failed" });
    return;
  }
  if (result_text !== undefined && result_text !== null && typeof result_text !== "string") {
    res.status(400).json({ error: "result_text must be a string or null" });
    return;
  }

  // Single atomic update; only succeeds for an allowed forward transition.
  const updated = await pool.query(
    `UPDATE sms_jobs
        SET status = $2, result_text = $3, updated_at = now()
      WHERE id = $1 AND status = ANY($4::text[])
      RETURNING id, status, result_text, updated_at`,
    [id, status, result_text ?? null, ALLOWED_FROM[status]],
  );
  if (updated.rows.length > 0) {
    res.json(updated.rows[0]);
    return;
  }

  // Not updated: find out why.
  const current = await pool.query(
    `SELECT id, status, result_text, updated_at FROM sms_jobs WHERE id = $1`,
    [id],
  );
  if (current.rows.length === 0) {
    res.status(404).json({ error: "SMS job not found" });
    return;
  }
  if (current.rows[0].status === status) {
    res.json(current.rows[0]); // already reported: idempotent
    return;
  }
  res.status(409).json({
    error: `Cannot change status from '${current.rows[0].status}' to '${status}'`,
  });
});
