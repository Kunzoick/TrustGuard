package com.trustguard.infrastructure.messaging;

import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.MessageListener;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import com.trustguard.shared.messaging.SignalHandler;

/**
 * The two listener containers (Rulings 157, 158, 161, 162, 165, 167 and 168). Both are programmatic, because an
 * annotated listener cannot be made inert when no handler exists. Both use manual acknowledgement, prefetch 10
 * (Rule 2.7), one consumer, never requeue a rejected message, and do not treat a missing queue as fatal: the
 * application starts with the broker down and the consumers attach when it returns (Rule 2.8). Consumer threads are
 * named "rabbit-consumer-...". A stopping container waits for the running message up to shutdown-timeout and hands
 * prefetched messages that have not started back to the queue unprocessed (Rule 9.9 step 3, force stop).
 *
 * <p>The main-queue container starts only with EXACTLY ONE SignalHandler bean (Ruling 165). With none, or with more
 * than one (even if one is primary), it is built but can never start, neither by auto-startup nor by an explicit
 * Lifecycle start (Ruling 168b): its start() does nothing, and one fixed WARN says so. The queue keeps its messages.
 *
 * <p>With exactly one ProcessedEventStore bean and dedupe.enabled, the handler is wrapped in a
 * {@link DeduplicatingSignalHandler} (Ruling 167). Otherwise the raw handler runs and one fixed WARN says
 * "duplicates may be handled twice". The decorator is never a bean. The whole configuration is off when
 * trustguard.messaging.consumer.enabled is false.
 */
@Configuration
@EnableConfigurationProperties({ConsumerProperties.class, DedupeProperties.class})
@ConditionalOnProperty(prefix = "trustguard.messaging.consumer", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class ConsumerConfig {

    private static final Logger log = LoggerFactory.getLogger(ConsumerConfig.class);
    private static final int PREFETCH_COUNT = 10;
    private static final int CONCURRENT_CONSUMERS = 1;
    private static final int EXACTLY_ONE = 1;
    private static final long RECOVERY_INTERVAL_MILLIS = 2000;
    private static final Duration NO_DEDUPE_TTL = Duration.ofHours(24);
    private static final String SIGNAL_THREAD_PREFIX = "rabbit-consumer-signals-";
    private static final String DEAD_LETTER_THREAD_PREFIX = "rabbit-consumer-dlq-";
    private static final String MESSAGE_INERT = "There is not exactly one SignalHandler bean; the signal consumer "
            + "stays inert and the queue keeps its messages.";
    private static final String MESSAGE_NO_DEDUPE = "No dedupe is active (exactly one ProcessedEventStore bean "
            + "and dedupe enabled are needed); duplicates may be handled twice.";
    private static final MessageListener INERT_LISTENER = message -> {
        throw new IllegalStateException("The inert signal consumer must never receive a message.");
    };

    /**
     * The container of the signals queue.
     *
     * @param connectionFactory the connection factory
     * @param messaging         the queue names
     * @param consumer          attempts, backoff and shutdown wait
     * @param dedupe            the dedupe switch and marker lifetime
     * @param handlers          the handler beans; exactly one is needed to start
     * @param stores            the dedupe store beans; exactly one is needed to deduplicate
     * @return the container, startable only when exactly one handler exists
     */
    @Bean(name = "signalConsumerContainer")
    public SimpleMessageListenerContainer signalConsumerContainer(ConnectionFactory connectionFactory,
                                                                  MessagingProperties messaging,
                                                                  ConsumerProperties consumer, DedupeProperties dedupe,
                                                                  ObjectProvider<SignalHandler> handlers,
                                                                  ObjectProvider<ProcessedEventStore> stores) {
        return build(connectionFactory, messaging, consumer, dedupe, handlers.stream().toList(),
                stores.stream().toList());
    }

    /**
     * The container of the signals queue without dedupe. Not a bean; kept for callers that need no store.
     *
     * @param connectionFactory the connection factory
     * @param messaging         the queue names
     * @param consumer          attempts, backoff and shutdown wait
     * @param handlers          the handler beans; exactly one is needed to start
     * @return the container, startable only when exactly one handler exists
     */
    public SimpleMessageListenerContainer signalConsumerContainer(ConnectionFactory connectionFactory,
                                                                  MessagingProperties messaging,
                                                                  ConsumerProperties consumer,
                                                                  ObjectProvider<SignalHandler> handlers) {
        return build(connectionFactory, messaging, consumer, new DedupeProperties(false, NO_DEDUPE_TTL),
                handlers.stream().toList(), List.of());
    }

    /**
     * The container of the dead-letter queue.
     *
     * @param connectionFactory the connection factory
     * @param messaging         the queue names
     * @param consumer          the shutdown wait
     * @return the container, always started
     */
    @Bean(name = "deadLetterConsumerContainer")
    public SimpleMessageListenerContainer deadLetterConsumerContainer(ConnectionFactory connectionFactory,
                                                                      MessagingProperties messaging,
                                                                      ConsumerProperties consumer) {
        return container(connectionFactory, messaging.deadLetterQueue(), new DeadLetterConsumer(), consumer,
                DEAD_LETTER_THREAD_PREFIX, true);
    }

    private static SimpleMessageListenerContainer build(ConnectionFactory connectionFactory,
                                                        MessagingProperties messaging, ConsumerProperties consumer,
                                                        DedupeProperties dedupe,
                                                        List<SignalHandler> handlers, List<ProcessedEventStore> stores){
        boolean unique = handlers.size() == EXACTLY_ONE;
        if (!unique) {
            log.warn(MESSAGE_INERT);
            return container(connectionFactory, messaging.queue(), INERT_LISTENER, consumer,

                    SIGNAL_THREAD_PREFIX, false);
        }
        SignalHandler handler = handlers.get(0);
        if (dedupe.enabled() && stores.size() == EXACTLY_ONE) {
            handler = new DeduplicatingSignalHandler(handler, stores.get(0));
        } else {
            log.warn(MESSAGE_NO_DEDUPE);
        }
        return container(connectionFactory, messaging.queue(), new SignalConsumer(handler, consumer), consumer,
                SIGNAL_THREAD_PREFIX, true);
    }

    private static SimpleMessageListenerContainer container(ConnectionFactory connectionFactory, String queue,
                                                            MessageListener listener, ConsumerProperties consumer,
                                                            String threadPrefix, boolean startable) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory) {
            @Override
            public void start() {
                if (startable) {
                    super.start();
                }
            }
        };
        container.setQueueNames(queue);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setPrefetchCount(PREFETCH_COUNT);
        container.setConcurrentConsumers(CONCURRENT_CONSUMERS);
        container.setMissingQueuesFatal(false);
        container.setDefaultRequeueRejected(false);
        container.setRecoveryInterval(RECOVERY_INTERVAL_MILLIS);
        container.setShutdownTimeout(consumer.shutdownTimeout().toMillis());
        container.setForceStop(true);
        container.setTaskExecutor(new SimpleAsyncTaskExecutor(threadPrefix));
        container.setAutoStartup(startable);
        container.setMessageListener(listener);
        return container;
    }
}