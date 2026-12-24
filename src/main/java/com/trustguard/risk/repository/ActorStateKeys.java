package com.trustguard.risk.repository;
import java.util.Objects;

import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;

/**
 * The only place in the risk module that builds a Redis key (Rule 4.1 Layer 5, Rule 8.3, Rulings 180, 185, 187).
 * Every method takes the tenant first, so a key without a tenant prefix cannot be written. The tenant id is a
 * canonical UUID of fixed length without a colon and the segments after it are constant, so different
 * (tenant, actor) pairs can never give the same key, whatever characters the actor id holds.
 *
 * <p>Ruling 185: the braces in Rule 8.3 ({tenantId}, {actorId}) are notation, like the placeholder {actorId}, and
 * not Redis hash tags. Keys are tenant:actor:actor-id:signals and tenant:lock:actor-id with no literal braces,
 * as in the dedupe and idempotency keys. A literal tenant hash tag would put all actors of a tenant in one slot,
 * against the V2 scaling plan of Rule 8.2. A later move to Redis Cluster must decide hash tags if one script ever
 * uses a state key and a lock key together.
 *
 * <p>Ruling 187: enforcement of "only this class builds keys" is structural, not complete. Static analysis cannot
 * prove it; the architecture tests check who uses the Redis template and the tenant-first signatures.
 */
public final class ActorStateKeys {
    private static final String ACTOR_SEGMENT = ":actor:";
    private static final String SIGNALS_SUFFIX = ":signals";
    private static final String LOCK_SEGMENT = ":lock:";
    private ActorStateKeys(){}

    //The key of the actor state hash
    public static String signals(TenantId tenantId, ActorId actorId) {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(actorId, "actorId");
        return tenantId.value() + ACTOR_SEGMENT + actorId.value() + SIGNALS_SUFFIX;
    }
    //The key of the cold-start rebuild lock
    public static String lock(TenantId tenantId, ActorId actorId) {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(actorId, "actorId");
        return tenantId.value() + LOCK_SEGMENT + actorId.value();
    }
}
