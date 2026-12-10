import { Router } from "express";
import { pool } from "../db";
import { wakeOneWaiter } from "../jobWaiters";
import { rateLimit } from "../rateLimit";

export const smsJobsRouter = Router();

const PHONE_PATTERN = /^\+?[0-9]{9,15}$/;
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const MAX_MESSAGE_LENGTH = 1000;
const LIST_LIMIT = 50;

const JOB_COLUMNS =
  "id, phone, message, status, result_text, created_at, claimed_at, updated_at";

// POST /api/sms-jobs  { phone, message }
// POST is limited to 10 per minute per client.
smsJobsRouter.post("/", rateLimit({ max: 10, windowMs: 60_000 }), async (req, res) => {
  const { phone, message } = (req.body ?? {}) as Record<string, unknown>;

  if (typeof phone !== "string" || phone.trim() === "") {
    res.status(400).json({ error: "phone is required and must be a non-empty string" });
    return;
  }
  if (typeof message !== "string" || message.trim() === "") {
    res.status(400).json({ error: "message is required and must be a non-empty string" });
    return;
  }

  const normalizedPhone = phone.replace(/[\s-]/g, "");
  if (!PHONE_PATTERN.test(normalizedPhone)) {
    res.status(400).json({
      error: "phone must be 9-15 digits, optionally starting with +",
    });
    return;
  }
  if (message.length > MAX_MESSAGE_LENGTH) {
    res.status(400).json({
      error: `message must be at most ${MAX_MESSAGE_LENGTH} characters`,
    });
    return;
  }

  const { rows } = await pool.query(
    `INSERT INTO sms_jobs (phone, message, status)
     VALUES ($1, $2, 'pending')
     RETURNING id, phone, message, status, created_at`,
    [normalizedPhone, message],
  );
  wakeOneWaiter();
  res.status(201).json(rows[0]);
});

// GET /api/sms-jobs  -> latest 50, newest first
smsJobsRouter.get("/", async (_req, res) => {
  const { rows } = await pool.query(
    `SELECT ${JOB_COLUMNS} FROM sms_jobs ORDER BY created_at DESC LIMIT $1`,
    [LIST_LIMIT],
  );
  res.json(rows);
});

// GET /api/sms-jobs/:id
smsJobsRouter.get("/:id", async (req, res) => {
  const { id } = req.params;
  if (!UUID_PATTERN.test(id)) {
    res.status(400).json({ error: "id must be a valid UUID" });
    return;
  }

  const { rows } = await pool.query(
    `SELECT ${JOB_COLUMNS} FROM sms_jobs WHERE id = $1`,
    [id],
  );
  if (rows.length === 0) {
    res.status(404).json({ error: "SMS job not found" });
    return;
  }
  res.json(rows[0]);
});
