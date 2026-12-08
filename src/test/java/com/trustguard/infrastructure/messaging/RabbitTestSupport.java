package com.trustguard.infrastructure.messaging;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Shared helpers of the B-011b tests: one singleton RabbitMQ container (rabbitmq:4.0.9, matching the stack), test
 * connection factories with publisher confirms and returns, real topology declaration through
 * {@link RabbitTopologyConfig}, a mutable clock, log capture and a polling wait.
 */
public final class RabbitTestSupport {

    /** The default names of {@link MessagingProperties}. */
    public static final MessagingProperties NAMES = new MessagingProperties("trustguard.signals.events",
            "trustguard.signals.dlx", "trustguard.signals.events.dlq");

    private static final String IMAGE = "rabbitmq:4.0.9";
    private static final String USER = "trustguard_test";
    private static final String PASSWORD = "trustguard-test-only";
    private static final int CONNECTION_TIMEOUT_MS = 2000;
    private static final long POLL_MILLIS = 50;

    private RabbitTestSupport() {
    }

    /** Holds the container so it starts on first use only. */
    private static final class Broker {
        private static final RabbitMQContainer CONTAINER = new RabbitMQContainer(DockerImageName.parse(IMAGE))
                .withAdminUser(USER).withAdminPassword(PASSWORD);

        static {
            CONTAINER.start();
        }
    }

    /**
     * The shared broker, started on first call.
     *
     * @return the running container
     */
    public static RabbitMQContainer broker() {
        return Broker.CONTAINER;
    }

    /**
     * A connection factory with correlated confirms and returns, as in production.
     *
     * @param host the broker host
     * @param port the broker port
     * @return a new factory; the caller destroys it
     */
    public static CachingConnectionFactory connectionFactory(String host, int port) {
        CachingConnectionFactory factory = new CachingConnectionFactory(host, port);
        factory.setUsername(USER);
        factory.setPassword(PASSWORD);
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        factory.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        return factory;
    }

    /**
     * A connection factory for the shared broker.
     *
     * @return a new factory; the caller destroys it
     */
    public static CachingConnectionFactory connectionFactory() {
        return connectionFactory(broker().getHost(), broker().getAmqpPort());
    }

    /**
     * Declares the real topology of {@link RabbitTopologyConfig} and empties both queues.
     *
     * @param factory the connection factory
     * @return the admin used
     */
    public static RabbitAdmin declareTopology(ConnectionFactory factory) {
        RabbitTopologyConfig config = new RabbitTopologyConfig();
        RabbitAdmin admin = new RabbitAdmin(factory);
        admin.declareExchange(config.signalsExchange());
        admin.declareExchange(config.deadLetterExchange(NAMES));
        admin.declareQueue(config.signalsQueue(NAMES));
        admin.declareQueue(config.deadLetterQueue(NAMES));
        admin.declareBinding(config.signalsBinding(config.signalsQueue(NAMES), config.signalsExchange()));
        admin.declareBinding(config.deadLetterBinding(config.deadLetterQueue(NAMES),
                config.deadLetterExchange(NAMES)));
        admin.purgeQueue(NAMES.queue(), false);
        admin.purgeQueue(NAMES.deadLetterQueue(), false);
        return admin;
    }

    /**
     * Waits until a condition holds.
     *
     * @param condition the condition
     * @param timeout   the longest wait
     * @return true if the condition held in time
     * @throws InterruptedException if the wait is interrupted
     */
    public static boolean waitFor(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long end = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(POLL_MILLIS);
        }
        return condition.getAsBoolean();
    }

    /**
     * Starts capturing the log events of a class.
     *
     * @param type the logging class
     * @return the appender holding the events
     */
    public static ListAppender<ILoggingEvent> capture(Class<?> type) {
        Logger logger = (Logger) LoggerFactory.getLogger(type);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    /**
     * Stops capturing.
     *
     * @param type     the logging class
     * @param appender the appender from {@link #capture}
     */
    public static void release(Class<?> type, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(type)).detachAppender(appender);
        appender.stop();
    }

    /**
     * The formatted messages of one level.
     *
     * @param appender the appender
     * @param level    the level
     * @return the messages in order
     */
    public static List<String> messages(ListAppender<ILoggingEvent> appender, Level level) {
        return List.copyOf(appender.list).stream().filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** A clock that only moves when the test says so. */
    public static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        /**
         * Creates the clock.
         *
         * @param start the first instant
         */
        public MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        /**
         * Moves the clock forward.
         *
         * @param amount how far
         */
        public void advance(Duration amount) {
            now.updateAndGet(instant -> instant.plus(amount));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}