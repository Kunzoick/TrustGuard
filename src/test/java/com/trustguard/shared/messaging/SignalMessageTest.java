package com.trustguard.shared.messaging;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.trustguard.shared.domain.EventId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.enums.EventType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B-011c AC 1 (Ruling 156): toString never prints the payload, and no component may be missing. */
class SignalMessageTest {

    private static final String SECRET = "SECRET-PAYLOAD-TEXT";

    @Test
    @DisplayName("toString shows the ids and the type but never the payload")
    void toStringHidesThePayload() {
        String eventId = UUID.randomUUID().toString();
        SignalMessage message = new SignalMessage(new EventId(eventId), new TenantId(UUID.randomUUID().toString()),
                EventType.LOGIN, "{\"note\":\"" + SECRET + "\"}");

        assertThat(message.toString()).contains(eventId).contains("LOGIN").doesNotContain(SECRET);
    }

    @Test
    @DisplayName("a missing component is rejected")
    void aMissingComponentIsRejected() {
        EventId eventId = new EventId(UUID.randomUUID().toString());
        TenantId tenantId = new TenantId(UUID.randomUUID().toString());

        assertThatThrownBy(() -> new SignalMessage(null, tenantId, EventType.LOGIN, "{}"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new SignalMessage(eventId, null, EventType.LOGIN, "{}"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new SignalMessage(eventId, tenantId, null, "{}"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new SignalMessage(eventId, tenantId, EventType.LOGIN, null))
                .isInstanceOf(NullPointerException.class);
    }
}