package com.trustguard.infrastructure.messaging;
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
 * The two listener containers (Rulings 157, 158, 161, 162 and 165). Both are programmatic, because an annotated
 * listener cannot be made inert when no handler exists. Both use manual acknowledgement, prefetch 10 (Rule 2.7),
 * one consumer, never requeue a rejected message, and do not treat a missing queue as fatal: the application
 * starts with the broker down and the consumers attach when it returns (Rule 2.8). Consumer threads are named
 * "rabbit-consumer-...". A stopping container waits for the running message up to shutdown-timeout and hands
 * prefetched messages that have not started back to the queue unprocessed (Rule 9.9 step 3, force stop).
 *
 * <p>The main-queue container starts only with EXACTLY ONE SignalHandler bean (Ruling 165). With none, or with
 * more than one (even if one is primary), it is built but never started, and one fixed WARN says so; the queue
 * keeps its messages. The whole configuration is off when trustguard.messaging.consumer.enabled is false.
 */
@Configuration
@EnableConfigurationProperties(ConsumerProperties.class)
@ConditionalOnProperty(prefix = "trustguard.messaging.consumer", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class ConsumerConfig {

    private static final Logger log = LoggerFactory.getLogger(ConsumerConfig.class);
    private static final int PREFETCH_COUNT = 10;
    private static final int CONCURRENT_CONSUMERS = 1;
    private static final int EXACTLY_ONE = 1;
    private static final long RECOVERY_INTERVAL_MILLIS = 2000;
    private static final String SIGNAL_THREAD_PREFIX = "rabbit-consumer-signals-";
    private static final String DEAD_LETTER_THREAD_PREFIX = "rabbit-consumer-dlq-";
    private static final String MESSAGE_INERT = "There is not exactly one SignalHandler bean; the signal consumer "
            + "stays inert and the queue keeps its messages.";
    private static final MessageListener INERT_LISTENER = message -> {
        throw new IllegalStateException("The inert signal consumer must never receive a message.");
    };
    //The container of the signals queue.
    @Bean(name = "signalConsumerContainer")
    public SimpleMessageListenerContainer signalConsumerContainer(ConnectionFactory connectionFactory,
                                                                  MessagingProperties messaging,
                                                                  ConsumerProperties consumer,
                                                                  ObjectProvider<SignalHandler> handlers){
        List<SignalHandler> candidates= handlers.stream().toList();
        boolean unique= candidates.size()== EXACTLY_ONE;
        if(!unique){
            log.warn(MESSAGE_INERT);
        }
        MessageListener listener =  unique ? new SignalConsumer(candidates.get(0), consumer) : INERT_LISTENER;
        return container(connectionFactory, messaging.queue(), listener, consumer, SIGNAL_THREAD_PREFIX, unique);
    }
    //The container of the dead-letter queue
    @Bean(name = "deadLetterConsumerContainer")
    public SimpleMessageListenerContainer deadLetterConsumerContainer(ConnectionFactory connectionFactory,
                                                                      MessagingProperties messaging,
                                                                      ConsumerProperties consumer){
        return container(connectionFactory, messaging.deadLetterQueue(), new DeadLetterConsumer(), consumer,
                DEAD_LETTER_THREAD_PREFIX, true);
    }
    private static SimpleMessageListenerContainer container(ConnectionFactory connectionFactory, String queue,
                                                            MessageListener listener, ConsumerProperties consumer,
                                                            String threadPrefix, boolean autoStartup){
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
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
        container.setAutoStartup(autoStartup);
        container.setMessageListener(listener);
        return container;
    }
}
