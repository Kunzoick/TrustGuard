package com.trustguard.risk.script;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * The atomic versioned write of the actor state (Rule 8.4, Ruling 182). KEYS[1] is the state key, ARGV[1] the
 * expected version ("-1" means the key must not exist), ARGV[2] the TTL in milliseconds, then field and value pairs.
 * An absent key with expected -1 is created; an existing key whose state_version equals the expected version is
 * updated; anything else returns 0, including an existing hash that has no state_version field. All fields are
 * written in one HMSET and the TTL is set in the same call, so a reader never sees a mixed hash and a stored key
 * always has a TTL. Versions are compared as numbers, not as text.
 */
public class ActorStateUpdateLuaScript {
    /**
     * The script text. The literal 'state_version' in the HGET call must equal
     * com.trustguard.risk.domain.ActorState.FIELD_STATE_VERSION; the integration test that stores a hash without
     * that field and the update tests fail if the two drift apart. (The script is a constant and cannot use the
     * Java constant.)
     */
    static final String SCRIPT = String.join("\n",
            "local key = KEYS[1]",
            "local expected = tonumber(ARGV[1])",
            "local ttl = tonumber(ARGV[2])",
            "local exists = redis.call('EXISTS', key)",
            "if expected == -1 then",
            "  if exists == 1 then return 0 end",
            "else",
            "  if exists == 0 then return 0 end",
            "  local current = tonumber(redis.call('HGET', key, 'state_version'))",
            "  if current == nil or current ~= expected then return 0 end",
            "end",
            "local fields = {}",
            "for i = 3, #ARGV do fields[#fields + 1] = ARGV[i] end",
            "redis.call('HMSET', key, unpack(fields))",
            "redis.call('PEXPIRE', key, ttl)",
            "return 1");
    private ActorStateUpdateLuaScript(){}
    //A new script object. DefaultRedisScript computes its SHA lazily and is thread-safe once built.
    public static RedisScript<Long> create(){
        return new DefaultRedisScript<>(SCRIPT, Long.class);
    }
}
