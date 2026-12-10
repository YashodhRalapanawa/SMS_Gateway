import { timingSafeEqual } from "node:crypto";
import type { NextFunction, Request, Response } from "express";

/** Constant-time string comparison (length mismatch returns early; that's not secret). */
export function keysMatch(provided: string, expected: string): boolean {
  const a = Buffer.from(provided);
  const b = Buffer.from(expected);
  return a.length === b.length && timingSafeEqual(a, b);
}

export function requireEnv(name: string): string {
  const value = process.env[name];
  if (!value) throw new Error(`${name} is not set (see .env.example)`);
  return value;
}

const WEB_API_KEY = requireEnv("WEB_API_KEY");

/** Requires header x-api-key to equal WEB_API_KEY. */
export function requireWebApiKey(req: Request, res: Response, next: NextFunction): void {
  const key = req.get("x-api-key");
  if (!key || !keysMatch(key, WEB_API_KEY)) {
    res.status(401).json({ error: "Invalid or missing API key" });
    return;
  }
  next();
}
