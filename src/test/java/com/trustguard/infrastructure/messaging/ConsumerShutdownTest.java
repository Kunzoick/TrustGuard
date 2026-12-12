package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.trustguard.shared.messaging.SignalHandler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-011c AC 5 (Rulings 162 and 165, Rule 9.9 step 3): closing the context waits for the running handler and its
 * ack, and a prefetched message that has not started goes back to the queue unprocessed.
 */
class ConsumerShutdownTest {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final long HANDLER_MILLIS = 800;
    private static final long WAIT_SECONDS = 20;

    private static void sleepQuietly() {
        try {
            Thread.sleep(HANDLER_MILLIS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void send(RabbitTemplate probe, String id) {
        probe.send(RabbitTopologyConfig.SIGNALS_EXCHANGE, "signals.login",
                MessageBuilder.withBody(("{\"eventId\":\"" + id + "\",\"tenantId\":\"" + UUID.randomUUID()
                                + "\",\"eventType\":\"LOGIN\"}").getBytes(StandardCharsets.UTF_8)).setMessageId(id)
                        .build());
    }

    @Test
    @DisplayName("closing the context waits for the running handler and its ack; the prefetched second message "
            + "is not processed and returns to the queue")
    void closingTheContextWaitsForTheRunningHandler() throws Exception {
        CachingConnectionFactory probeFactory = RabbitTestSupport.connectionFactory();
        RabbitAdmin admin = RabbitTestSupport.declareTopology(probeFactory);
        RabbitTemplate probe = new RabbitTemplate(probeFactory);
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean();
        AtomicInteger calls = new AtomicInteger();
        SignalHandler handler = message -> {
            calls.incrementAndGet();
            started.countDown();
            sleepQuietly();
            finished.set(true);
        };
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        try {
            context.registerBean("connectionFactory", CachingConnectionFactory.class,
                    () -> RabbitTestSupport.connectionFactory());
            context.registerBean("signalHandler", SignalHandler.class, () -> handler);
            context.register(RabbitTopologyConfig.class, ConsumerConfig.class);
            context.refresh();
            send(probe, UUID.randomUUID().toString());
            send(probe, UUID.randomUUID().toString());
            assertThat(started.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(RabbitTestSupport.waitFor(() -> admin.getQueueInfo(NAMES.queue()).getMessageCount() == 0,
                    Duration.ofSeconds(WAIT_SECONDS))).as("both delivered, none ready").isTrue();
            assertThat(finished).isFalse();

            context.close();

            assertThat(finished).as("the handler finished before the close returned").isTrue();
            assertThat(calls).as("only the running message was handled").hasValue(1);
            assertThat(RabbitTestSupport.waitFor(() -> admin.getQueueInfo(NAMES.queue()).getMessageCount() == 1,
                    Duration.ofSeconds(WAIT_SECONDS))).as("the first is acked, the second is back").isTrue();
            assertThat(admin.getQueueInfo(NAMES.deadLetterQueue()).getMessageCount()).isZero();
        } finally {
            context.close();
            probeFactory.destroy();
        }
    }
}