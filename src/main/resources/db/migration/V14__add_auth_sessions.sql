CREATE TABLE videoops_auth_sessions (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES videoops_users(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    revoke_reason VARCHAR(32),
    CHECK (expires_at > created_at)
);
CREATE INDEX videoops_auth_sessions_user_idx ON videoops_auth_sessions(user_id);
CREATE INDEX videoops_auth_sessions_expiry_idx ON videoops_auth_sessions(expires_at);

CREATE TABLE videoops_refresh_tokens (
    token_hash CHAR(64) PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES videoops_auth_sessions(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    consumed_at TIMESTAMPTZ
);
CREATE INDEX videoops_refresh_tokens_session_idx ON videoops_refresh_tokens(session_id);
CREATE UNIQUE INDEX videoops_refresh_one_active_idx ON videoops_refresh_tokens(session_id) WHERE consumed_at IS NULL;
