
CREATE TABLE job_outbox (
    id UUID PRIMARY KEY,

    job_id UUID NOT NULL
        REFERENCES render_jobs(id),

    event_type VARCHAR(40) NOT NULL,
    
    status VARCHAR(20) NOT NULL
        DEFAULT 'PENDING',

    attempt_count INTEGER NOT NULL DEFAULT 0,

    next_attempt_at TIMESTAMPTZ NOT NULL
        DEFAULT NOW(),

    locked_until TIMESTAMPTZ,

    created_at TIMESTAMPTZ NOT NULL
        DEFAULT NOW(),

    sent_at TIMESTAMPTZ,

    last_error TEXT,

    CONSTRAINT chk_outbox_status
        CHECK (status IN (
            'PENDING',
            'IN_FLIGHT',
            'SENT',
            'DEAD'
        )),

    CONSTRAINT chk_outbox_attempts
        CHECK (attempt_count >= 0),

    CONSTRAINT uq_job_outbox_event
        UNIQUE (job_id, event_type)
);

CREATE INDEX idx_job_outbox_dispatch
    ON job_outbox (
        status,
        next_attempt_at,
        created_at
    )
    WHERE status IN ('PENDING', 'IN_FLIGHT');
