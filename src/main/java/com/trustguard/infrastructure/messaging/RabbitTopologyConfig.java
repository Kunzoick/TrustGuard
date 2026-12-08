package com.trustguard.infrastructure.messaging;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The RabbitMQ topology of the signals pipeline and the one outbox template (Rule 2.7, Rulings 146, 147 and 153).
 * The exchange name and the routing key pattern are architectural constants; the queue names come from
 * {@link MessagingProperties}. The beans are declared by Spring Boot's RabbitAdmin when a connection opens, so a
 * broker that is down at startup gets its topology when it comes back (Rule 2.8). The dead-letter exchange is a
 * durable fanout exchange: dead letters keep their original routing key and a fanout exchange ignores it, so no
 * binding per key is needed. The main queue sets only x-dead-letter-exchange.
 *
 * <p>The template is built once: mandatory, publisher confirms and returns come from the connection factory
 * (spring.rabbitmq.publisher-confirm-type and publisher-returns). Defining it makes Boot's own template back off,
 * so spring.rabbitmq.template.* no longer applies. Only OutboxPublisher may depend on it.
 */
@Configuration
@EnableConfigurationProperties(MessagingProperties.class)
public class RabbitTopologyConfig {

    /** The signals exchange (Rule 2.7). */
    public static final String SIGNALS_EXCHANGE = "trustguard.signals";
    /** Every routing key of the signals exchange starts with this prefix. */
    public static final String ROUTING_KEY_PREFIX = "signals.";
    /** The binding pattern of the main queue. */
    public static final String ROUTING_KEY_PATTERN = "signals.*";

    private static final boolean DURABLE = true;
    private static final boolean AUTO_DELETE = false;

    /**
     * The topic exchange of all behavioral events.
     *
     * @return a durable topic exchange
     */
    @Bean
    public TopicExchange signalsExchange() {
        return new TopicExchange(SIGNALS_EXCHANGE, DURABLE, AUTO_DELETE);
    }

    /**
     * The dead-letter exchange.
     *
     * @param properties the configured names
     * @return a durable fanout exchange
     */
    @Bean
    public FanoutExchange deadLetterExchange(MessagingProperties properties) {
        return new FanoutExchange(properties.deadLetterExchange(), DURABLE, AUTO_DELETE);
    }

    /**
     * The main queue, with the dead-letter exchange argument only.
     *
     * @param properties the configured names
     * @return a durable queue
     */
    @Bean
    public Queue signalsQueue(MessagingProperties properties) {
        return QueueBuilder.durable(properties.queue()).deadLetterExchange(properties.deadLetterExchange()).build();
    }

    /**
     * The dead-letter queue.
     *
     * @param properties the configured names
     * @return a durable queue
     */
    @Bean
    public Queue deadLetterQueue(MessagingProperties properties) {
        return QueueBuilder.durable(properties.deadLetterQueue()).build();
    }

    /**
     * Binds the main queue to the signals exchange with signals.*.
     *
     * @param queue    the main queue
     * @param exchange the signals exchange
     * @return the binding
     */
    @Bean
    public Binding signalsBinding(@Qualifier("signalsQueue") Queue queue,
                                  @Qualifier("signalsExchange") TopicExchange exchange) {
        return BindingBuilder.bind(queue).to(exchange).with(ROUTING_KEY_PATTERN);
    }

    /**
     * Binds the dead-letter queue to the fanout exchange.
     *
     * @param queue    the dead-letter queue
     * @param exchange the dead-letter exchange
     * @return the binding
     */
    @Bean
    public Binding deadLetterBinding(@Qualifier("deadLetterQueue") Queue queue,
                                     @Qualifier("deadLetterExchange") FanoutExchange exchange) {
        return BindingBuilder.bind(queue).to(exchange);
    }

    /**
     * The single template of the outbox publisher (Ruling 147).
     *
     * @param connectionFactory the connection factory with confirms and returns enabled
     * @return the template
     */
    @Bean(name = "outboxRabbitTemplate")
    public RabbitTemplate outboxRabbitTemplate(ConnectionFactory connectionFactory) {
        return buildOutboxTemplate(connectionFactory);
    }

    /**
     * Builds the outbox template; tests use this method so they run the real construction.
     *
     * @param connectionFactory the connection factory
     * @return a mandatory template with its returns callback set once
     */
    public static RabbitTemplate buildOutboxTemplate(ConnectionFactory connectionFactory) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMandatory(true);
        template.setReturnsCallback(RabbitTopologyConfig::ignoreReturned);
        return template;
    }

    // The returned message is read from CorrelationData by OutboxPublisher; this callback is set once here and
    // never per publish call (Roadmap AC 6). It has nothing to do.
    private static void ignoreReturned(ReturnedMessage returned) {
        // intentionally empty: see the comment above
    }
}