-- V18: B-012 (Feedback). The data foundation for V3 weight recalibration (Rules 8.10, 11.6, 12.2, 12.3, 12.5,
-- Rulings 171, 172).
--
-- feedback_annotations records every feedback action. (decision_id, decision_occurred_at) is a plain locator
-- into audit_decisions, not a foreign key (Ruling 171): a key into a partitioned table would block partition
-- drops in B-026, exactly as V12 explains for the outbox. The locator is optional because confirmed-fraud and
-- trusted are keyed by actor (Rule 12.2); the first CHECK keeps the two columns together. A correction
-- (FALSE_POSITIVE) is made on a specific decision (Rule 12.2), so the second CHECK requires the locator for it.
-- Tenant integrity of the locator rests on the tests, not on a constraint.
--
-- signal_adjustment_events holds the signal values at feedback time. Rule 7.2 gives signals as raw doubles
-- and states no range, so only the column type limits the value. The composite foreign key to (tenant_id, id)
-- of the annotation keeps a row inside one tenant, because foreign key checks bypass RLS.
--
-- Both tables: RLS ENABLE and FORCE, one policy each in the V11 form. Grants SELECT, INSERT only (Ruling 172
-- spirit): annotations are never updated, corrections are new rows (Rule 11.6).

CREATE TABLE feedback_annotations (
    id                          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id                   UUID NOT NULL REFERENCES tenants(id),
    actor_id                    TEXT NOT NULL CHECK (char_length(actor_id) > 0),
    decision_id                 UUID,
    decision_occurred_at        TIMESTAMPTZ,
    feedback_type               VARCHAR(20) NOT NULL
        CHECK (feedback_type IN ('CONFIRMED_FRAUD', 'MARKED_TRUSTED', 'FALSE_POSITIVE')),
    signals_at_feedback_time    JSONB NOT NULL DEFAULT '{}',
    submitted_at                TIMESTAMPTZ NOT NULL DEFAULT now(),
    submitted_by_key_id         VARCHAR(128) NOT NULL,
    CONSTRAINT feedback_annotations_tenant_id_id_key UNIQUE (tenant_id, id),
    CONSTRAINT feedback_annotations_locator_check
        CHECK ((decision_id IS NULL) = (decision_occurred_at IS NULL)),
    CONSTRAINT feedback_annotations_correction_locator_check
        CHECK (feedback_type <> 'FALSE_POSITIVE' OR decision_id IS NOT NULL)
);

CREATE INDEX idx_feedback_annotations_tenant_decision
    ON feedback_annotations (tenant_id, decision_id);

CREATE TABLE signal_adjustment_events (
    id                        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id                 UUID NOT NULL REFERENCES tenants(id),
    feedback_annotation_id    UUID NOT NULL,
    signal_name               VARCHAR(100) NOT NULL CHECK (char_length(signal_name) > 0),
    signal_value_at_time      NUMERIC(5,4) NOT NULL,
    outcome_action            VARCHAR(20)
        CHECK (outcome_action IN ('ALLOW', 'BLOCK', 'CHALLENGE')),
    created_at                TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT signal_adjustment_events_annotation_fkey
        FOREIGN KEY (tenant_id, feedback_annotation_id) REFERENCES feedback_annotations (tenant_id, id)
);

CREATE INDEX idx_signal_adjustment_events_tenant_annotation
    ON signal_adjustment_events (tenant_id, feedback_annotation_id);

ALTER TABLE feedback_annotations ENABLE ROW LEVEL SECURITY;
ALTER TABLE feedback_annotations FORCE ROW LEVEL SECURITY;
CREATE POLICY feedback_annotations_tenant_isolation ON feedback_annotations
    USING      (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE signal_adjustment_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE signal_adjustment_events FORCE ROW LEVEL SECURITY;
CREATE POLICY signal_adjustment_events_tenant_isolation ON signal_adjustment_events
    USING      (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

GRANT SELECT, INSERT ON feedback_annotations TO trustguard_app;
GRANT SELECT, INSERT ON signal_adjustment_events TO trustguard_app;