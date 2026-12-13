ALTER TABLE videoops_users ALTER COLUMN password_hash DROP NOT NULL;
ALTER TABLE videoops_users
    ADD COLUMN auth_provider VARCHAR(10) NOT NULL DEFAULT 'LOCAL',
    ADD COLUMN google_sub VARCHAR(255) UNIQUE,
    ADD COLUMN email_verified_at TIMESTAMPTZ,
    ADD COLUMN last_login_at TIMESTAMPTZ,
    ADD COLUMN display_name VARCHAR(200),
    ADD COLUMN profile_picture_url VARCHAR(2048),
    ADD CONSTRAINT videoops_users_provider_check CHECK (
        (auth_provider = 'LOCAL' AND password_hash IS NOT NULL AND google_sub IS NULL)
        OR (auth_provider = 'GOOGLE' AND password_hash IS NULL AND google_sub IS NOT NULL
            AND email_verified_at IS NOT NULL)
    );

CREATE TABLE videoops_google_challenges (
    nonce_hash CHAR(64) PRIMARY KEY,
    browser_hash CHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX videoops_google_challenges_expiry_idx ON videoops_google_challenges(expires_at);
