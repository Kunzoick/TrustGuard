package com.trustguard.risk.repository;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import com.trustguard.risk.config.ActorStateRedisConfig;
import com.trustguard.risk.domain.ActorState;
import com.trustguard.risk.script.ActorLockReleaseLuaScript;
import com.trustguard.risk.script.ActorStateUpdateLuaScript;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.RedisUnavailableException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/**
 * The Redis side of the actor state (Rules 8.2 to 8.5, 7.10, 9.6, Rulings 181 to 184, 190, 195). It is the only
 * class of the risk module that uses the Redis template.
 *
 * <p>{@link #find} reads the hash and its remaining lifetime in ONE pipelined round trip. An absent hash is empty: a
 * cold, evicted or expired actor cannot be told apart here and this class does not try (Rule 8.2). A damaged hash
 * throws ActorStateBuildException naming the field. After a hit, a lifetime below half of the configured TTL (or no
 * lifetime at all) is reset with one PEXPIRE; a failed refresh is logged and never fails the read (Rule 7.10).
 *
 * <p>{@link #compareAndSet} is one Lua script call (Ruling 182). {@link #restoreIfAbsent} (Ruling 195) runs the same
 * script with expected version -1 but keeps the version of the state it is given, because a state rebuilt from
 * PostgreSQL carries the PostgreSQL version. {@link #tryLock} and {@link #unlock} are the cold-start lock of Rule 8.5
 * (Ruling 190): SET NX PX with a random token, and a Lua compare-and-delete, so a holder whose lock expired can
 * never delete the lock of another worker.
 *
 * <p>Every Redis call goes through the circuit breaker redis-actor-state (Rule 9.6): an open breaker or a Redis
 * failure becomes a RedisUnavailableException with fixed text and no cause. A miss and a damaged hash are results,
 * not failures; parsing happens outside the breaker. Logs carry exception class names only (Ruling 118).
 */
@Repository
public class RedisActorStateRepository {
    private static final Logger log = LoggerFactory.getLogger(RedisActorStateRepository.class);
    private static final long EXPECTED_ABSENT = -1;
    private static final long PTTL_NO_EXPIRY = -1;
    private static final long PTTL_KEY_GONE = -2;
    private static final int HALF = 2;
    private static final int PIPELINE_RESULTS = 2;
    private static final String MESSAGE_FAILED = "Actor state Redis call failed. exception={}";
    private static final String MESSAGE_REFRESH_SKIPPED = "Actor state TTL refresh was skipped. exception={}";
    private static final String MESSAGE_UNAVAILABLE = "Redis actor state is unavailable.";
    private static final String MESSAGE_OPEN = "The Redis actor state circuit breaker is open.";
    private static final String MESSAGE_PIPELINE = "Unexpected pipeline result.";
    private static final String MESSAGE_TTL = "ttl must be at least one millisecond.";
    private static final String MESSAGE_EXPECTED = "expectedVersion must be -1 or a valid state version.";
    private static final String MESSAGE_NEXT_VERSION = "next state version must be expectedVersion + 1.";
    private static final String MESSAGE_CREATE_VERSION = "a state created with expectedVersion -1 must be version 0.";
    private static final String MESSAGE_TOKEN = "token must not be blank.";

    //What one pipelined read returned
    private record RawRead(Map<String, String> hash, long remainingMillis){}
    private final StringRedisTemplate redis;
    private final CircuitBreaker breaker;
    private final RedisScript<Long> updateScript= ActorStateUpdateLuaScript.create();
    private final RedisScript<Long> releaseScript= ActorLockReleaseLuaScript.create();

    //Creates the repository
    public RedisActorStateRepository(StringRedisTemplate redis,
                                     @Qualifier(ActorStateRedisConfig.BREAKER_BEAN_NAME) CircuitBreaker breaker) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.breaker = Objects.requireNonNull(breaker, "breaker");
    }
    //Reads the state of an actor and refreshes its lifetime lazily
    public Optional<ActorState> find(TenantId tenantId, ActorId actorId, Duration ttl) {
        requireTtl(ttl);
        String key = ActorStateKeys.signals(tenantId, actorId);
        RawRead raw = guarded(() -> readRaw(key));
        if (raw.hash().isEmpty()) {
            return Optional.empty();
        }
        ActorState state = ActorState.fromHash(raw.hash());
        refreshIfNeeded(key, raw.remainingMillis(), ttl);
        return Optional.of(state);
    }
    //writes the next state if the stored version is the expected one
    public boolean compareAndSet(TenantId tenantId, ActorId actorId, ActorState next, long expectedVersion,
                                 Duration ttl) {
        requireTtl(ttl);
        Objects.requireNonNull(next, "next");
        requireVersions(next, expectedVersion);
        return runUpdateScript(ActorStateKeys.signals(tenantId, actorId), next, expectedVersion, ttl);
    }
    //Writes a state rebuilt from PostgreSQL only if no hash exists. The state keeps its own version (Ruling 195).
    public boolean restoreIfAbsent(TenantId tenantId, ActorId actorId, ActorState restored, Duration ttl) {
        requireTtl(ttl);
        Objects.requireNonNull(restored, "restored");
        return runUpdateScript(ActorStateKeys.signals(tenantId, actorId), restored, EXPECTED_ABSENT, ttl);
    }
    //Takes the cold-start lock for lockTtl. Returns the token of the holder, or empty if somebody else holds it.
    public Optional<String> tryLock(TenantId tenantId, ActorId actorId, Duration lockTtl) {
        requireTtl(lockTtl);
        String key = ActorStateKeys.lock(tenantId, actorId);
        String token = UUID.randomUUID().toString();
        Boolean acquired = guarded(() -> redis.opsForValue().setIfAbsent(key, token, lockTtl));
        return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
    }
    //Releases the lock only if it still holds this token. Returns true if the lock was deleted.
    public boolean unlock(TenantId tenantId, ActorId actorId, String token) {
        Objects.requireNonNull(token, "token");
        if (token.isBlank()) {
            throw new IllegalArgumentException(MESSAGE_TOKEN);
        }
        String key = ActorStateKeys.lock(tenantId, actorId);
        Long result = guarded(() -> redis.execute(releaseScript, List.of(key), token));
        return Long.valueOf(1L).equals(result);
    }
    private boolean runUpdateScript(String key, ActorState next, long expectedVersion, Duration ttl) {
        List<String> args = new ArrayList<>();
        args.add(Long.toString(expectedVersion));
        args.add(Long.toString(ttl.toMillis()));
        next.toHash().forEach((field, value) -> {
            args.add(field);
            args.add(value);
        });
        Long result = guarded(() -> redis.execute(updateScript, List.of(key), args.toArray()));
        return Long.valueOf(1L).equals(result);
    }
    private static void requireTtl(Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.toMillis() < 1) {
            throw new IllegalArgumentException(MESSAGE_TTL);
        }
    }
    private static void requireVersions(ActorState next, long expectedVersion) {
        if (expectedVersion < EXPECTED_ABSENT || expectedVersion >= ActorState.MAX_STATE_VERSION) {
            throw new IllegalArgumentException(MESSAGE_EXPECTED);
        }
        if (expectedVersion == EXPECTED_ABSENT) {
            if (next.stateVersion() != 0) {
                throw new IllegalArgumentException(MESSAGE_CREATE_VERSION);
            }
        } else if (next.stateVersion() != expectedVersion + 1) {
            throw new IllegalArgumentException(MESSAGE_NEXT_VERSION);
        }
    }
    //One round trip: HGETALL & PTTL together. The key bytes use the template's UTF-8 string form.
    private RawRead readRaw(String key) {
        byte[] rawKey = key.getBytes(StandardCharsets.UTF_8);
        List<Object> results = redis.executePipelined((RedisCallback<Object>) connection -> {
            connection.hashCommands().hGetAll(rawKey);
            connection.keyCommands().pTtl(rawKey);
            return null;
        });
        if (results == null || results.size() != PIPELINE_RESULTS) {
            throw new IllegalStateException(MESSAGE_PIPELINE);
        }
        return new RawRead(asMap(results.get(0)), asLong(results.get(1)));
    }
    private static Map<String, String> asMap(Object value) {
        Map<String, String> copy = new LinkedHashMap<>();
        if (value == null) {
            return copy;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalStateException(MESSAGE_PIPELINE);
        }
        map.forEach((field, content) -> copy.put(asText(field), asText(content)));
        return copy;
    }
    private static String asText(Object value) {
        return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(value);
    }
    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalStateException(MESSAGE_PIPELINE);
    }
    //reset only below 50% of the TTL; a key without any lifetime is a defect and is fixed here
    private void refreshIfNeeded(String key, long remainingMillis, Duration ttl) {
        if (remainingMillis == PTTL_KEY_GONE) {
            return;
        }
        long ttlMillis = ttl.toMillis();
        boolean below = remainingMillis == PTTL_NO_EXPIRY || remainingMillis * HALF < ttlMillis;
        if (!below) {
            return;
        }
        byte[] rawKey = key.getBytes(StandardCharsets.UTF_8);
        try {
            guarded(() -> redis.execute((RedisCallback<Boolean>) connection ->
                    connection.keyCommands().pExpire(rawKey, ttlMillis)));
        } catch (RuntimeException ex) {
            log.warn(MESSAGE_REFRESH_SKIPPED, ex.getClass().getSimpleName());
        }
    }
    private <T> T guarded(java.util.function.Supplier<T> call) {
        try {
            return breaker.executeSupplier(call);
        } catch (CallNotPermittedException ex) {
            log.debug(MESSAGE_OPEN);
            throw new RedisUnavailableException(MESSAGE_OPEN);
        } catch (RuntimeException ex) {
            log.warn(MESSAGE_FAILED, ex.getClass().getSimpleName());
            throw new RedisUnavailableException(MESSAGE_UNAVAILABLE);
        }
    }
}
