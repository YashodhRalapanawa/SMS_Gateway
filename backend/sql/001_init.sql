CREATE TABLE IF NOT EXISTS sms_jobs (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    phone       text        NOT NULL,
    message     text        NOT NULL,
    status      text        NOT NULL DEFAULT 'pending'
                CONSTRAINT sms_jobs_status_check
                CHECK (status IN ('pending', 'claimed', 'sent', 'delivered', 'failed', 'unknown')),
    result_text text,
    created_at  timestamptz NOT NULL DEFAULT now(),
    claimed_at  timestamptz,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS sms_jobs_status_created_at_idx
    ON sms_jobs (status, created_at);
