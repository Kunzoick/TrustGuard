package com.trustguard.infrastructure.messaging;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.trustguard.shared.domain.EventId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.enums.EventType;
import com.trustguard.shared.error.SignalHandlingException;
import com.trustguard.shared.messaging.SignalMessage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B-011d AC 2 (Rule 159): the decorator against a fake store keyed by tenant id and event id. */
class DeduplicatingSignalHandlerTest {

    private static final String SECRET = "SECRET-PAYLOAD-TEXT";
    private static final String EXCEPTION_SECRET = "boom-secret-text";

    /** An in-memory store that records the order of its calls and can fail on demand. */
    private static final class FakeStore implements ProcessedEventStore {
        private final Set<String> done = new HashSet<>();
        private final List<String> events;
        private boolean failCheck;
        private boolean failMark;

        FakeStore(List<String> events) {
            this.events = events;
        }

        private static String keyOf(SignalMessage message) {
            return message.tenantId().value() + ":" + message.eventId().value();
        }

        @Override
        public boolean isProcessed(SignalMessage message) {
            events.add("check");
            if (failCheck) {
                throw new IllegalStateException(EXCEPTION_SECRET);
            }
            return done.contains(keyOf(message));
        }

        @Override
        public void markProcessed(SignalMessage message) {
            events.add("mark");
            if (failMark) {
                throw new IllegalStateException(EXCEPTION_SECRET);
            }
            done.add(keyOf(message));
        }
    }

    private final List<String> events = new ArrayList<>();
    private final FakeStore store = new FakeStore(events);
    private ListAppender<ILoggingEvent> logs;
    private Level previousLevel;

    @BeforeEach
    void captureLogs() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DeduplicatingSignalHandler.class);
        previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        logs = RabbitTestSupport.capture(DeduplicatingSignalHandler.class);
    }

    @AfterEach
    void releaseLogs() {
        RabbitTestSupport.release(DeduplicatingSignalHandler.class, logs);
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DeduplicatingSignalHandler.class))
                .setLevel(previousLevel);
    }

    private static SignalMessage message(String eventId, String tenantId) {
        return new SignalMessage(new EventId(eventId), new TenantId(tenantId), EventType.LOGIN,
                "{\"note\":\"" + SECRET + "\"}");
    }

    private static SignalMessage newMessage() {
        return message(UUID.randomUUID().toString(), UUID.randomUUID().toString());
    }

    private String allLogText() {
        return String.join("\n", logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
    }

    @Test
    @DisplayName("a duplicate calls the inner handler once: the second delivery returns without calling it")
    void aDuplicateCallsTheInnerHandlerOnce() {
        SignalMessage message = newMessage();
        DeduplicatingSignalHandler handler = new DeduplicatingSignalHandler(m -> events.add("handler"), store);

        handler.handle(message);
        handler.handle(message);

        assertThat(events).containsExactly("check", "handler", "mark", "check");
        assertThat(RabbitTestSupport.messages(logs, Level.DEBUG)).hasSize(1);
    }

    @Test
    @DisplayName("the same event id under a different tenant is not processed: the inner handler runs again")
    void theSameEventIdUnderAnotherTenantIsNotProcessed() {
        String eventId = UUID.randomUUID().toString();
        DeduplicatingSignalHandler handler = new DeduplicatingSignalHandler(m -> events.add("handler"), store);

        handler.handle(message(eventId, UUID.randomUUID().toString()));
        handler.handle(message(eventId, UUID.randomUUID().toString()));

        assertThat(events).containsExactly("check", "handler", "mark", "check", "handler", "mark");
    }

    @Test
    @DisplayName("the marker is written after the inner handler returns, never before")
    void theMarkerComesAfterTheHandler() {
        DeduplicatingSignalHandler handler = new DeduplicatingSignalHandler(m -> events.add("handler"), store);

        handler.handle(newMessage());

        assertThat(events.indexOf("handler")).isLessThan(events.indexOf("mark"));
    }

    @Test
    @DisplayName("a failing inner handler leaves no marker and its exception passes through unchanged")
    void aFailingHandlerLeavesNoMarker() {
        SignalHandlingException failure = new SignalHandlingException("try again", true);
        DeduplicatingSignalHandler handler = new DeduplicatingSignalHandler(m -> {
            throw failure;
        }, store);

        assertThatThrownBy(() -> handler.handle(newMessage())).isSameAs(failure);
        assertThat(events).containsExactly("check");
    }

    @Test
    @DisplayName("a failed check runs the handler, and only a class name is logged")
    void aFailedCheckRunsTheHandler() {
        store.failCheck = true;
        DeduplicatingSignalHandler handler = new DeduplicatingSignalHandler(m -> events.add("handler"), store);

        handler.handle(newMessage());

        assertThat(events).contains("handler");
        assertThat(allLogText()).contains("IllegalStateException").doesNotContain(EXCEPTION_SECRET);
    }

    @Test
    @DisplayName("a failed marker write throws nothing and logs only a class name")
    void aFailedMarkerWriteThrowsNothing() {
        store.failMark = true;
        DeduplicatingSignalHandler handler = new DeduplicatingSignalHandler(m -> events.add("handler"), store);

        handler.handle(newMessage());

        assertThat(events).contains("handler", "mark");
        assertThat(allLogText()).contains("IllegalStateException").doesNotContain(EXCEPTION_SECRET);
    }

    @Test
    @DisplayName("no log line contains a key, an id or exception text")
    void noLogLineLeaksIdsOrText() {
        SignalMessage message = newMessage();
        DeduplicatingSignalHandler handler = new DeduplicatingSignalHandler(m -> { }, store);
        handler.handle(message);
        handler.handle(message);
        store.failCheck = true;
        handler.handle(message);
        store.failCheck = false;
        store.failMark = true;
        handler.handle(newMessage());

        assertThat(logs.list).isNotEmpty();
        assertThat(allLogText()).doesNotContain(message.eventId().value())
                .doesNotContain(message.tenantId().value()).doesNotContain(":consumed:")
                .doesNotContain(SECRET).doesNotContain(EXCEPTION_SECRET);
    }
}