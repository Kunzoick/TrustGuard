package com.trustguard.ratelimit.velocity;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the velocity counter (Rulings 219, 221, 224 and 225), bound from the trustguard.velocity prefix and
 * validated at startup. A bad value stops the application with an IllegalStateException that names the property and
 * never contains the value, as OutboxProperties does (Ruling 233, accepted by ADR-012). The backend is also checked
 * by VelocityCounterConfig, which rejects redis until the Redis counter exists (V2).
 *
 * <p>Both key limits are configuration, because memory is the only resource the in-memory counter can exhaust. The
 * Javadoc of InMemoryVelocityCounter gives the memory estimate (UNVERIFIED) behind the defaults. Debt F14: one large
 * tenant is capped at maxKeysPerTenant keys; raise it by configuration if a real tenant needs more.
 *
 * @param backend          memory or redis, exactly and in lower case; memory by default; fed by VELOCITY_BACKEND
 * @param maxKeys          the most counters kept for all tenants together; 50,000 by default, at least 1,000 and
 *                         at most 10,000,000 (Ruling 237), so no count can wrap
 * @param maxKeysPerTenant the most counters kept for one tenant; 12,500 by default, at least 100 and at most maxKeys
 */
@ConfigurationProperties("trustguard.velocity")
public record VelocityProperties(
        @DefaultValue("memory") String backend,
        @DefaultValue("50000") int maxKeys,
        @DefaultValue("12500") int maxKeysPerTenant) {
    //The backend value of the in-memory counter.
    public static final String BACKEND_MEMORY = "memory";
    // The backend value of the Redis counter
    public static final String BACKEND_REDIS = "redis";
    // The fixed message of a backend that is neither memory nor redis.
    public static final String MESSAGE_BACKEND = "trustguard.velocity.backend must be memory or redis.";
    static final int MIN_MAX_KEYS = 1_000;
    static final int MIN_KEYS_PER_TENANT = 100;
    static final int MAX_KEYS_LIMIT = InMemoryVelocityCounter.MAX_KEYS_LIMIT;
    private static final String PROPERTY_MAX_KEYS = "trustguard.velocity.max-keys";
    private static final String PROPERTY_KEYS_PER_TENANT = "trustguard.velocity.max-keys-per-tenant";

    //Validates the three settings
    public VelocityProperties {
        if (!BACKEND_MEMORY.equals(backend) && !BACKEND_REDIS.equals(backend)) {
            throw new IllegalStateException(MESSAGE_BACKEND);
        }
        if (maxKeys < MIN_MAX_KEYS || maxKeys > MAX_KEYS_LIMIT) {
            throw new IllegalStateException(PROPERTY_MAX_KEYS + " must be between " + MIN_MAX_KEYS + " and "
                    + MAX_KEYS_LIMIT + ".");
        }
        if (maxKeysPerTenant < MIN_KEYS_PER_TENANT || maxKeysPerTenant > maxKeys) {
            throw new IllegalStateException(PROPERTY_KEYS_PER_TENANT + " must be at least " + MIN_KEYS_PER_TENANT
                    + " and at most " + PROPERTY_MAX_KEYS + ".");
        }
    }
}
