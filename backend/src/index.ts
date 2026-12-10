import "dotenv/config";
import cors from "cors";
import express, { type NextFunction, type Request, type Response } from "express";
import path from "node:path";
import { requireWebApiKey } from "./auth";
import { deviceRouter } from "./routes/device";
import { smsJobsRouter } from "./routes/smsJobs";
import { startStuckJobSweeper } from "./stuckJobs";

const app = express();
const port = Number(process.env.PORT) || 3000;
const host = "0.0.0.0";

app.use(cors());
app.use(express.json());

app.get("/health", (_req, res) => {
  res.json({ ok: true });
});

// Test page (plain HTML); the page itself asks for the access key.
app.get("/test", (_req, res) => {
  res.sendFile(path.resolve(__dirname, "..", "public", "test.html"));
});

app.use("/api/sms-jobs", requireWebApiKey, smsJobsRouter);
app.use("/api/device", deviceRouter);

// Unknown routes -> JSON 404
app.use((_req, res) => {
  res.status(404).json({ error: "Not found" });
});

// Global error handler (Express 5 forwards rejected async handlers here)
app.use((err: unknown, _req: Request, res: Response, _next: NextFunction) => {
  const status =
    typeof err === "object" && err !== null && "status" in err &&
    typeof err.status === "number" && err.status >= 400 && err.status < 600
      ? err.status
      : 500;

  if (status >= 500) {
    console.error(err);
    res.status(status).json({ error: "Internal server error" });
    return;
  }

  // Client errors raised by middleware, e.g. malformed JSON from express.json()
  const message =
    err instanceof SyntaxError ? "Malformed JSON body" :
    err instanceof Error ? err.message : "Bad request";
  res.status(status).json({ error: message });
});

app.listen(port, host, () => {
  console.log(`Server listening on http://${host}:${port}`);
  startStuckJobSweeper();
});
