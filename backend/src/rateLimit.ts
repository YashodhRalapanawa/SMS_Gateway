import type { NextFunction, Request, Response } from "express";

/**
 * Simple in-memory sliding-window rate limit, per client IP.
 * Resets when the server restarts; fine for a single instance.
 */
export function rateLimit(options: { max: number; windowMs: number }) {
  const hits = new Map<string, number[]>();

  // Forget idle clients now and then so the map can't grow forever.
  setInterval(() => {
    const cutoff = Date.now() - options.windowMs;
    for (const [client, times] of hits) {
      if (times[times.length - 1] <= cutoff) hits.delete(client);
    }
  }, options.windowMs).unref();

  return (req: Request, res: Response, next: NextFunction): void => {
    const now = Date.now();
    const client = req.ip ?? "unknown";
    const recent = (hits.get(client) ?? []).filter((t) => t > now - options.windowMs);

    if (recent.length >= options.max) {
      const retryAfterSec = Math.ceil((recent[0] + options.windowMs - now) / 1000);
      res.setHeader("Retry-After", String(retryAfterSec));
      res.status(429).json({ error: `Too many requests, try again in ${retryAfterSec}s` });
      hits.set(client, recent);
      return;
    }

    recent.push(now);
    hits.set(client, recent);
    next();
  };
}
