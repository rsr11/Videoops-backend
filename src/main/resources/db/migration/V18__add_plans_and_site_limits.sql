-- A1: every user has a plan; limits are looked up by plan (see videoops_api.plan.PlanCatalog).
-- Only FREE is assigned for the beta; PRO and AGENCY are allowed so paid plans need no new migration.
ALTER TABLE videoops_users
    ADD COLUMN plan VARCHAR(16) NOT NULL DEFAULT 'FREE',
    ADD CONSTRAINT videoops_users_plan_known CHECK (plan IN ('FREE', 'PRO', 'AGENCY'));

-- A2: conversions started per UTC day across all users. One row per day; the conditional
-- upsert in QuotaService locks it, so two requests at the limit cannot both get through.
CREATE TABLE videoops_site_usage (
    usage_day DATE PRIMARY KEY,
    jobs INTEGER NOT NULL DEFAULT 0 CHECK (jobs >= 0)
);

-- A2: site switches, changeable at runtime with SQL (no restart). Exactly one row.
--   Pause new uploads and jobs:  UPDATE videoops_site_settings SET paused = TRUE,  updated_at = now();
--   Resume:                      UPDATE videoops_site_settings SET paused = FALSE, updated_at = now();
CREATE TABLE videoops_site_settings (
    id BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    paused BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO videoops_site_settings (id) VALUES (TRUE);