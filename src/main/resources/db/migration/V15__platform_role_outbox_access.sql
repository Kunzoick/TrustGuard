-- V15: B-011a. Platform access path for the outbox poller (Rule 3.3, Rulings 127, 135 and 136).
--
-- A dedicated login role reads and updates outbox_events of ALL tenants. It is not BYPASSRLS, because that
-- would bypass row level security on every table the role can reach. Its rights are narrow: SELECT on
-- outbox_events, UPDATE on four columns only, and nothing on any other table. No INSERT, DELETE or TRUNCATE.
-- The password is a Flyway placeholder resolved from configuration, the same way V7 does it (Rule 15.3). Flyway
-- does not substitute placeholders inside dollar quotes, so the value sits in plain single quotes and must not
-- contain a quote, backslash, semicolon, dollar sign, whitespace or control character; the application checks
-- this at startup (Ruling 145).
--
-- next_attempt_at is the backoff schedule of the poller: NULL means due now (Ruling 136).

ALTER TABLE outbox_events ADD COLUMN next_attempt_at TIMESTAMPTZ;

CREATE ROLE trustguard_platform
    WITH LOGIN
    PASSWORD '${trustguardPlatformPassword}'
    NOSUPERUSER
    NOBYPASSRLS
    NOCREATEDB
    NOCREATEROLE;

GRANT SELECT ON outbox_events TO trustguard_platform;
GRANT UPDATE (status, retry_count, published_at, next_attempt_at) ON outbox_events TO trustguard_platform;

-- The existing tenant policy has no TO clause and keeps governing trustguard_app. Permissive policies combine
-- with OR, so these two add access for the platform role only.
CREATE POLICY outbox_events_platform_select ON outbox_events
    FOR SELECT TO trustguard_platform
    USING (true);

CREATE POLICY outbox_events_platform_update ON outbox_events
    FOR UPDATE TO trustguard_platform
    USING (true)
    WITH CHECK (true);