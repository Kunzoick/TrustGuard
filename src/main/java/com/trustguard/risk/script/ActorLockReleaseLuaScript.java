package com.trustguard.risk.script;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * The release of the cold-start lock (Rule 8.5, Ruling 190): compare and delete in one atomic call. KEYS[1] is the
 * lock key and ARGV[1] the token of the holder. The key is deleted only if it still holds that token, so a holder
 * whose lock expired and was taken by another worker can never delete the other worker's lock. Returns 1 if the key
 * was deleted and 0 otherwise.
 */
public final class ActorLockReleaseLuaScript {
    /** The script text. */
    static final String SCRIPT = String.join("\n",
            "if redis.call('GET', KEYS[1]) == ARGV[1] then",
            "  return redis.call('DEL', KEYS[1])",
            "end",
            "return 0");
    private ActorLockReleaseLuaScript() {
    }
    //A new script object. DefaultRedisScript computes its SHA lazily and is thread-safe once built.
    public static RedisScript<Long> create() {
        return new DefaultRedisScript<>(SCRIPT, Long.class);
    }
}
