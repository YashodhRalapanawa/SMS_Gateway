CREATE TABLE IF NOT EXISTS devices (
    id         text        PRIMARY KEY,
    last_seen  timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);
