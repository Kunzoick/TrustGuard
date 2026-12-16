package com.trustguard.infrastructure.messaging;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;

import com.rabbitmq.client.Channel;

/**
 * Reads the dead-letter queue (Ruling 160). Per message it logs one ERROR: the tenant and event ids when they are
 * readable UUIDs, and the reason of the first x-death entry when it is one of the known broker reasons. It never
 * logs the payload, then acknowledges. It never requeues or republishes: the event stays durable in PostgreSQL.
 */
public class DeadLetterConsumer implements ChannelAwareMessageListener{
    private static final Logger log = LoggerFactory.getLogger(DeadLetterConsumer.class);
    private static final String HEADER_X_DEATH = "x-death";
    private static final String KEY_REASON = "reason";
    private static final String REASON_UNKNOWN = "unknown";
    private static final Set<String> KNOWN_REASONS = Set.of("rejected", "expired", "maxlen", "delivery_limit");
    private static final boolean SINGLE_MESSAGE = false;
    private static final String MESSAGE_DEAD_LETTER = "Dead-lettered signal message. reason={} tenantId={} eventId={}";

    @Override
    public void onMessage(Message message, Channel channel) throws IOException {
        Map<String, Object> fields = SignalConsumer.fields(message);
        String tenantLog = SignalConsumer.logId(fields.get(SignalConsumer.KEY_TENANT_ID));
        String eventLog = SignalConsumer.logId(fields.get(SignalConsumer.KEY_EVENT_ID));
        log.error(MESSAGE_DEAD_LETTER, reasonOf(message), tenantLog, eventLog);
        channel.basicAck(message.getMessageProperties().getDeliveryTag(), SINGLE_MESSAGE);
    }
    //The reason of the first x-death entry, or unknown when the header is missing, odd or not known reason
    static String reasonOf(Message message) {
        Object header = message.getMessageProperties().getHeaders().get(HEADER_X_DEATH);
        if (header instanceof List<?> deaths && !deaths.isEmpty() && deaths.get(0) instanceof Map<?, ?> first) {
            Object reason = first.get(KEY_REASON);
            if (reason != null && KNOWN_REASONS.contains(reason.toString())) {
                return reason.toString();
            }
        }
        return REASON_UNKNOWN;
    }
}
