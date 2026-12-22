-- V17: B-012 (Audit decisions). One immutable row per checkRisk() decision (Rules 11.1, 11.2, 11.5, Rulings
-- 170, 172, 175, 176).
--
-- Range-partitioned by occurred_at, monthly, with the function pattern of V10. The primary key includes the
-- partition key. decision_id is an application-generated UUID v7 (no default).
--
-- Audit tier (Rule 11.2, Ruling 175): FULL rows carry the config snapshot and the signals; STANDARD rows do
-- not, so both columns are nullable and a CHECK requires them for FULL. Rule 10.5 says: "AGGREGATE audit tier
-- stores only daily counts - no per-decision records", so AGGREGATE is not an allowed value here.
--
-- Outcome shapes (Rules 7.2, 9.1, 9.2, 9.4, Ruling 176): OK has score, action and a confidence other than
-- NONE. DEGRADED has no score, confidence NONE and the tenant's action. ERROR has no score and no action.
-- Each rule is a separate named constraint. A CHECK passes on NULL, so the DEGRADED check tests the
-- confidence for NOT NULL explicitly.
--
-- Immutability at the database layer (Rule 11.5, Ruling 172): per-command policies, FOR SELECT and FOR INSERT
-- only, and grants SELECT, INSERT only. There is no UPDATE or DELETE policy and no such grant, so UPDATE and
-- DELETE fail with SQLSTATE 42501 instead of silently affecting zero rows.
--
-- The composite foreign key to projects(tenant_id, id) uses the unique constraint of V14 (Ruling 47).
-- No other table has a foreign key into this one (Ruling 171): it would block partition drops (B-026).
-- Grants are on the parent only, never on partitions (Ruling 38). The partition function is SECURITY
-- DEFINER like V10; its owner is the Flyway user until decision 10 is closed.

CREATE OR REPLACE FUNCTION create_audit_decisions_partition(p_month_start date)
RETURNS text
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public, pg_temp
SET lock_timeout = '5s'
AS $$
DECLARE
    v_current_month  date;
    v_earliest_month date;
    v_latest_month   date;
    v_partition_name text;
    v_lower_bound    text;
    v_upper_bound    text;
BEGIN
    IF p_month_start IS NULL OR EXTRACT(DAY FROM p_month_start) <> 1 THEN
        RAISE EXCEPTION 'p_month_start must be the first day of a month'
            USING ERRCODE = '22023';
    END IF;

    v_current_month  := date_trunc('month', now() AT TIME ZONE 'UTC')::date;
    v_earliest_month := (v_current_month - interval '1 month')::date;
    v_latest_month   := (v_current_month + interval '12 months')::date;

    IF p_month_start < v_earliest_month THEN
        RAISE EXCEPTION 'p_month_start is earlier than the previous month'
            USING ERRCODE = '22023';
    END IF;
    IF p_month_start > v_latest_month THEN
        RAISE EXCEPTION 'p_month_start is more than 12 months ahead'
            USING ERRCODE = '22023';
    END IF;

    v_partition_name := 'audit_decisions_' || to_char(p_month_start, 'YYYY_MM');
    v_lower_bound := to_char(p_month_start, 'YYYY-MM-DD') || ' 00:00:00+00';
    v_upper_bound := to_char((p_month_start + interval '1 month')::date, 'YYYY-MM-DD') || ' 00:00:00+00';

    EXECUTE format(
        'CREATE TABLE IF NOT EXISTS public.%I PARTITION OF public.audit_decisions FOR VALUES FROM (%L) TO (%L)',
        v_partition_name, v_lower_bound, v_upper_bound);

    RETURN v_partition_name;
END;
$$;

-- PostgreSQL grants EXECUTE to PUBLIC by default; only the application role may call this.
REVOKE ALL ON FUNCTION create_audit_decisions_partition(date) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION create_audit_decisions_partition(date) TO trustguard_app;

CREATE TABLE audit_decisions (
    decision_id               UUID NOT NULL,
    occurred_at               TIMESTAMPTZ NOT NULL,
    tenant_id                 UUID NOT NULL REFERENCES tenants(id),
    project_id                UUID NOT NULL,
    actor_id                  TEXT NOT NULL CHECK (char_length(actor_id) > 0),
    correlation_id            UUID NOT NULL,
    heuristic_engine_version  VARCHAR(50) NOT NULL,
    audit_tier                VARCHAR(10) NOT NULL
        CONSTRAINT audit_decisions_audit_tier_check CHECK (audit_tier IN ('FULL', 'STANDARD')),
    tenant_config_snapshot    JSONB,
    signals                   JSONB,
    outcome_status            VARCHAR(20) NOT NULL
        CONSTRAINT audit_decisions_outcome_status_check CHECK (outcome_status IN ('OK', 'DEGRADED', 'ERROR')),
    outcome_action            VARCHAR(20)
        CONSTRAINT audit_decisions_outcome_action_check CHECK (outcome_action IN ('ALLOW', 'BLOCK', 'CHALLENGE')),
    outcome_score             NUMERIC(5,4)
        CONSTRAINT audit_decisions_outcome_score_check CHECK (outcome_score BETWEEN 0 AND 1),
    outcome_confidence        VARCHAR(10)
        CONSTRAINT audit_decisions_outcome_confidence_check
            CHECK (outcome_confidence IN ('HIGH', 'MEDIUM', 'LOW', 'NONE')),
    outcome_reasons           JSONB NOT NULL DEFAULT '[]',
    latency_ms                INTEGER NOT NULL CHECK (latency_ms >= 0),
    decision_type             VARCHAR(30) NOT NULL
        CONSTRAINT audit_decisions_decision_type_check
            CHECK (decision_type IN ('NORMAL', 'COLD_ACTOR', 'DEGRADED', 'FALLBACK', 'FEEDBACK_CORRECTED')),
    PRIMARY KEY (decision_id, occurred_at),
    CONSTRAINT audit_decisions_tenant_project_fkey
        FOREIGN KEY (tenant_id, project_id) REFERENCES projects (tenant_id, id),
    -- Ruling 175 (Rule 11.2): a FULL row carries the snapshot and the signals.
    CONSTRAINT audit_decisions_full_tier_detail_check
        CHECK (audit_tier <> 'FULL' OR (tenant_config_snapshot IS NOT NULL AND signals IS NOT NULL)),
    -- Ruling 176: an OK outcome has a score and an action.
    CONSTRAINT audit_decisions_ok_outcome_check
        CHECK (outcome_status <> 'OK' OR (outcome_score IS NOT NULL AND outcome_action IS NOT NULL)),
    -- Rule 9.2: OK carries a confidence other than NONE.
    CONSTRAINT audit_decisions_ok_confidence_check
        CHECK (outcome_status <> 'OK' OR (outcome_confidence IS NOT NULL AND outcome_confidence <> 'NONE')),
    -- Rules 9.1, 9.2 and 9.4: DEGRADED has no score, confidence NONE and the tenant's degradedAction.
    CONSTRAINT audit_decisions_degraded_outcome_check
        CHECK (outcome_status <> 'DEGRADED'
               OR (outcome_score IS NULL
                   AND outcome_confidence IS NOT NULL AND outcome_confidence = 'NONE'
                   AND outcome_action IS NOT NULL)),
    -- Rule 9.2: ERROR has no score and no action.
    CONSTRAINT audit_decisions_error_outcome_check
        CHECK (outcome_status <> 'ERROR' OR (outcome_score IS NULL AND outcome_action IS NULL))
) PARTITION BY RANGE (occurred_at);

CREATE INDEX idx_audit_decisions_tenant_actor_occurred
    ON audit_decisions (tenant_id, actor_id, occurred_at);

ALTER TABLE audit_decisions ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_decisions FORCE ROW LEVEL SECURITY;
CREATE POLICY audit_decisions_select_isolation ON audit_decisions
    FOR SELECT
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY audit_decisions_insert_isolation ON audit_decisions
    FOR INSERT
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON audit_decisions TO trustguard_app;

-- First two monthly partitions: the current UTC month and the next, as V11 does.
SELECT create_audit_decisions_partition(
    date_trunc('month', now() AT TIME ZONE 'UTC')::date);
SELECT create_audit_decisions_partition(
    (date_trunc('month', now() AT TIME ZONE 'UTC') + interval '1 month')::date);