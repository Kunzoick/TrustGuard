-- V16: B-012 (Actor state). Durable source for the Redis actor state (Rules 8.1, 8.3, 8.5, Ruling 173).
--
-- Redis holds the live hash {tenantId}:actor:{actorId}:signals (Rule 8.3). This table is the PostgreSQL
-- source that cold-start rebuild reads (Rule 8.5), so the key is (tenant_id, actor_id) with no project_id,
-- exactly like the Redis key. The nine fields of Rule 8.3 are columns; state_version is the optimistic
-- concurrency counter of Rule 8.4.
--
-- The 0 to 1 range of the two scores and the non-negative counters are ruled by the B-012 brief (Ruling 173);
-- Rule 8.3 lists the fields but states no range. Scores are NUMERIC(5,4).
-- There is no freshness column on purpose: Rule 9.3 measures the age of the Redis write, not of this row.
--
-- RLS (Rule 4.1 Layer 4, Rulings 39, 40): ENABLE and FORCE, one policy with USING and WITH CHECK in the
-- NULLIF form of V11. Grants (Ruling 173): SELECT, INSERT, UPDATE. No DELETE, no TRUNCATE.

CREATE TABLE actor_state (
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    actor_id            TEXT NOT NULL CHECK (char_length(actor_id) > 0),
    state_version       BIGINT NOT NULL DEFAULT 0 CHECK (state_version >= 0),
    behavioral_trust    NUMERIC(5,4) NOT NULL CHECK (behavioral_trust BETWEEN 0 AND 1),
    device_familiarity  NUMERIC(5,4) NOT NULL CHECK (device_familiarity BETWEEN 0 AND 1),
    velocity_1s         INTEGER NOT NULL DEFAULT 0 CHECK (velocity_1s >= 0),
    velocity_10s        INTEGER NOT NULL DEFAULT 0 CHECK (velocity_10s >= 0),
    velocity_1h         INTEGER NOT NULL DEFAULT 0 CHECK (velocity_1h >= 0),
    distinct_ip_7d      INTEGER NOT NULL DEFAULT 0 CHECK (distinct_ip_7d >= 0),
    last_seen_at        TIMESTAMPTZ NOT NULL,
    suspicion_flags     TEXT[] NOT NULL DEFAULT '{}',
    PRIMARY KEY (tenant_id, actor_id)
);

ALTER TABLE actor_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE actor_state FORCE ROW LEVEL SECURITY;
CREATE POLICY actor_state_tenant_isolation ON actor_state
    USING      (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT, UPDATE ON actor_state TO trustguard_app;