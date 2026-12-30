package com.trustguard.risk.domain;
import java.util.Objects;

/**
 * The outcome of one cold-start load (B-013b AC 1, Ruling 188): exactly four cases, so a caller cannot forget one.
 * Found came from Redis. Rebuilt came from PostgreSQL. NoHistory means no row exists anywhere, a new actor.
 * Degraded means the state could not be established; mapping it to the tenant's degradedAction belongs to the
 * scoring batch (Rule 9.4), not to this module part.
 *
 * <p>A Degraded result carries a fixed reason name and never a value, so it can be logged and counted as is.
 */
public sealed interface ColdStartResult {
    //Why a load ended as Degraded
    enum DegradedReason{
        //The time budget ended before a state was available
        REBUILD_TIMEOUT,
        //The rebuild executor had no room, The rebuild never ran
        EXECUTOR_SATURATED,
        //the PostgreSQL read failed, after the permitted attempts
        POSTGRES_UNAVAILABLE,
        // Redis is unavailable and PostgreSQL holds no row, so no state can be established
        REDIS_UNAVAILABLE,
        //A stored hash or row is damaged. It is never read as an absent state
        STATE_INVALID,
        //The calling thread was interrupted while it waited.
        INTERRUPTED
    }
    //The state was in redis
    record Found(ActorState state) implements ColdStartResult{
        //rejects a missing state
        public Found{
            Objects.requireNonNull(state, "state");
        }
    }
    //The state was rebuilt from postgreSQL, and its version is the postgreSQL version
    record Rebuilt(ActorState state) implements ColdStartResult{
        //rejects a missing state
        public Rebuilt {
            Objects.requireNonNull(state, "state");
        }
    }
    //No row exists in redis or postgreSQL, a new actor. Nothing is written anywhere
    record NoHistory() implements ColdStartResult{}
    //The state could not be established
    record Degraded(DegradedReason reason) implements ColdStartResult{
        public Degraded {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
