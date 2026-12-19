package com.trustguard.infrastructure.messaging;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.trustguard.shared.messaging.SignalMessage;

/**
 * The Redis side of the consumer dedupe (Rulings 126, 166 and 118). The key is
 * {tenantId}:consumed:{eventId} (the tenant prefix of Rule 8.3) and the value is "1", written with SET NX and the
 * configured TTL, so a second write leaves the first marker and its lifetime. Redis is a trusted store (Ruling 126).
 *
 * <p>Both methods fail open: a failed check counts as "not processed", a failed write is only logged. A log line
 * holds a fixed text and the exception class name, never the key, an id or the exception object (Ruling 118).
 */
@Component
@EnableConfigurationProperties(DedupeProperties.class)
public class RedisProcessedEventStore implements ProcessedEventStore{
    private static final Logger log = LoggerFactory.getLogger(RedisProcessedEventStore.class);
    private static final String KEY_INFIX = ":consumed:";
    private static final String MARKER = "1";
    private static final String MESSAGE_CHECK_FAILED =
            "The dedupe check failed; the event is treated as not processed. exception={}";
    private static final String MESSAGE_MARK_FAILED = "The dedupe marker could not be written. exception={}";

    private final StringRedisTemplate redis;
    private final DedupeProperties properties;

    //creates the store
    public RedisProcessedEventStore(StringRedisTemplate redis, DedupeProperties properties){
        this.redis= Objects.requireNonNull(redis, "redis");
        this.properties= Objects.requireNonNull(properties, "properties");
    }
    @Override
    public boolean isProcessed(SignalMessage message){
        try{
            return Boolean.TRUE.equals(redis.hasKey(keyOf(message)));
        }catch(RuntimeException ex){
            log.warn(MESSAGE_CHECK_FAILED, ex.getClass().getSimpleName());
            return false;
        }
    }
    @Override
    public void markProcessed(SignalMessage message){
        try{
            redis.opsForValue().setIfAbsent(keyOf(message), MARKER, properties.ttl());
        }catch(RuntimeException ex){
            log.warn(MESSAGE_MARK_FAILED, ex.getClass().getSimpleName());
        }
    }
    private static String keyOf(SignalMessage message){
        return message.tenantId().value()+ KEY_INFIX+ message.eventId().value();
    }
}
