package com.trustguard.shared.messaging;
import java.util.Objects;

import com.trustguard.shared.domain.EventId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.enums.EventType;

/**
 * One signal message as the consumer hands it to a {@link SignalHandler} (Ruling 156). The payload is the claim
 * check text of the outbox message (ids and kinds, Ruling 99). toString never prints it (Rule 14.7).
 *
 * @param eventId     the event id
 * @param tenantId    the tenant of the event
 * @param eventType   the event type
 * @param payloadJson the message body as JSON text
 */
public record SignalMessage(EventId eventId, TenantId tenantId, EventType eventType, String payloadJson) {
    //Rejects a missing component
    public SignalMessage{
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(payloadJson, "payloadJson");
    }
    @Override
    public String toString(){
        return "SignalMessage[eventId="+ eventId.value()+ ". tenantId="+ tenantId.value()+ ", eventType="
                + eventType+ "]";
    }
}
