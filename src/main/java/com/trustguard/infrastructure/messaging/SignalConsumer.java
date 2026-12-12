package com.trustguard.infrastructure.messaging;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;

import com.rabbitmq.client.Channel;
import com.trustguard.shared.domain.EventId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.enums.EventType;
import com.trustguard.shared.error.SignalHandlingException;
import com.trustguard.shared.messaging.SignalHandler;
import com.trustguard.shared.messaging.SignalMessage;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The manual-ack listener of the signals queue (Rulings 157, 158, 163 and 164). It parses the body with a private
 * mapper, checks that the message id property and the body eventId are the same UUID, and calls the handler.
 *
 * <p>Handler returns: ack. Malformed message: reject without requeue, so it dead-letters. Malformed means a body
 * above {@link #MAX_BODY_BYTES} (never decoded), bad JSON, a duplicate key anywhere in the body, nesting beyond
 * Jackson's limit, an unknown event type, an event id, tenant id or message id that is not a canonical UUID, or an
 * id mismatch. All parsing and building sits inside one catch of RuntimeException, so nothing but a channel failure
 * leaves {@link #onMessage}: a poison message must never stay unacknowledged and hold a prefetch slot (Ruling 163).
 * A retryable {@link SignalHandlingException}: up to maxAttempts attempts here with a doubling pause, then reject.
 * Any other handler exception: reject at once. A message is never requeued. Every reject logs one ERROR with a
 * fixed reason code and the tenant and event ids when they are canonical UUIDs, never the payload or an exception
 * message (Rule 14.7). An interrupted pause (shutdown) leaves the message unacknowledged, so the broker redelivers.
 */

public class SignalConsumer implements ChannelAwareMessageListener{
    //what the handler loop ended with
    private enum Result{ HANDLED, NON_RETRYABLE, EXHAUSTED, UNEXPECTED, INTERRUPTED}
    /*
    The largest body that is decoded. The message is a claim check of ids & kinds, far below the 32768-chars
    canonical payload cap, which is used here as the upperbound
     */
    static final int MAX_BODY_BYTES= 32_768;
    //the text logged for an id that is missing or is not a canonical UUID
    static final String UNREADABLE= "unreadable";
    //Json key of the event id in the outbox message body
    static final String KEY_EVENT_ID= "eventId";
    //json key of the tenant id in the outbox message body
    static final String KEY_TENANT_ID= "tenantId";

    private static final Logger log = LoggerFactory.getLogger(SignalConsumer.class);
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final String KEY_EVENT_TYPE = "eventType";
    private static final String NOT_TEXT = "";
    private static final boolean SINGLE_MESSAGE = false;
    private static final boolean NO_REQUEUE = false;
    private static final String REASON_MALFORMED = "MALFORMED";
    private static final String REASON_NON_RETRYABLE = "NON_RETRYABLE";
    private static final String REASON_RETRIES_EXHAUSTED = "RETRIES_EXHAUSTED";
    private static final String REASON_UNEXPECTED = "HANDLER_FAILED";
    private static final String MESSAGE_REJECTED = "Signal message rejected. reason={} tenantId={} eventId={}";
    private static final String MESSAGE_INTERRUPTED =
            "The signal consumer was interrupted; the message stays unacknowledged for redelivery.";
    private final SignalHandler handler;
    private final ConsumerProperties properties;

    //creates the consumer
    public SignalConsumer(SignalHandler handler, ConsumerProperties properties){
        this.handler= Objects.requireNonNull(handler, "handler");
        this.properties= Objects.requireNonNull(properties, "properties");
    }
    @Override
    public void onMessage(Message message, Channel channel) throws IOException{
        long tag= message.getMessageProperties().getDeliveryTag();
        Map<String, Object> fields= fields(message);
        String tenantLog= logId(fields.get(KEY_TENANT_ID));
        String eventLog= logId(fields.get(KEY_EVENT_ID));
        Optional<SignalMessage> signal =  signalOf(message, fields);
        if(signal.isEmpty()){
            reject(channel, tag, REASON_MALFORMED, tenantLog, eventLog);
            return;
        }
        Result result= handleWithRetry(signal.get());
        switch (result){
            case HANDLED -> channel.basicAck(tag, SINGLE_MESSAGE);
            case NON_RETRYABLE -> reject(channel, tag, REASON_NON_RETRYABLE, tenantLog, eventLog);
            case EXHAUSTED -> reject(channel, tag, REASON_RETRIES_EXHAUSTED, tenantLog, eventLog);
            case UNEXPECTED -> reject(channel, tag, REASON_UNEXPECTED, tenantLog, eventLog);
            case INTERRUPTED -> log.warn(MESSAGE_INTERRUPTED);
        }
    }
    private Result handleWithRetry(SignalMessage signal){
        for(int attempt= 1; attempt <= properties.maxAttempts(); attempt++){
            try{
                handler.handle(signal);
                return Result.HANDLED;
            }catch(SignalHandlingException ex){
                if(!ex.retryable()){
                    return Result.NON_RETRYABLE;
                }
                if(attempt== properties.maxAttempts()){
                    return Result.EXHAUSTED;
                }
                if(!pause(attempt)){
                    return Result.INTERRUPTED;
                }
            }catch (RuntimeException ex){
                return Result.UNEXPECTED;
            }
        }
        return Result.EXHAUSTED;
    }
    private boolean pause(int failedAttempts){
        try{
            Thread.sleep(properties.delayAfterFailure(failedAttempts).toMillis());
            return true;
        }catch (InterruptedException ex){
            Thread.currentThread().interrupt();
            return false;
        }
    }
    private static void reject(Channel channel, long tag, String reason, String tenantLog, String eventLog)
            throws IOException{
        log.error(MESSAGE_REJECTED, reason, tenantLog, eventLog);
        channel.basicReject(tag, NO_REQUEUE);
    }
    //reads the body as a json object. A body that is too large, is not json, has a duplicate key or is nested too
    //deeply, or is not an object, gives an empty map. Nothing is thrown
    static Map<String, Object> fields(Message message){
        byte[] body= message.getBody();
        if(body== null || body.length > MAX_BODY_BYTES){
            return Map.of();
        }
        try{
            Object parsed= MAPPER.readValue(new String(body, StandardCharsets.UTF_8), Object.class);
            Map<String, Object> copy= new HashMap<>();
            if(parsed instanceof Map<?, ?>map){
                map.forEach((key, value) -> {
                    if(key instanceof String name){
                        copy.put(name, value);
                    }
                });
            }
            return copy;
        }catch (RuntimeException ex){
            return Map.of();
        }
    }
    //An id that is safe to log: the canonical uuid text, or unreadable
    static String logId(Object value){
        return uuidOf(value).map(UUID::toString).orElse(UNREADABLE);
    }
    //A strict UUID: the text must be the canonical form, uuid.fromString alone also accepts shortened forms
    // such as 1-1-1-1-1
    static Optional<UUID> uuidOf(Object value){
        if(value instanceof String text){
            try{
                UUID uuid= UUID.fromString(text);
                if(uuid.toString().equalsIgnoreCase(text)){
                    return Optional.of(uuid);
                }
            }catch (IllegalArgumentException ex){
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
    private static Optional<SignalMessage> signalOf(Message message, Map<String, Object> fields){
        try{
            Optional<UUID> eventId= uuidOf(fields.get(KEY_EVENT_ID));
            Optional<UUID> tenantId= uuidOf(fields.get(KEY_TENANT_ID));
            Optional<UUID> messageId= uuidOf(message.getMessageProperties().getMessageId());
            if(eventId.isEmpty() || tenantId.isEmpty() || messageId.isEmpty() ||
                    !eventId.get().equals(messageId.get())){
                return Optional.empty();
            }
            EventType type = EventType.valueOf(text(fields.get(KEY_EVENT_TYPE)));
            return Optional.of(new SignalMessage(new EventId(eventId.get().toString()),
                    new TenantId(tenantId.get().toString()), type,
                    new String(message.getBody(), StandardCharsets.UTF_8)));
        }catch (RuntimeException ex){
            return Optional.empty();
        }
    }
    private static String text(Object value){
        return value instanceof String text ? text : NOT_TEXT;
    }
}
