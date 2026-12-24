package com.trustguard.risk;

import java.time.Duration;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One singleton Redis container for the risk tests, with the same image tag as RedisTestSupport. A test of the risk
 * package may not import the infrastructure package (ModuleDependencyTest analyzes tests too), so it has its own
 * helper. The container starts on first use only; the caller destroys the factories.
 */
public final class RiskRedisTestSupport {

    private static final String IMAGE = "redis:7.4-alpine";
    private static final int REDIS_PORT = 6379;
    private static final String UNREACHABLE_HOST = "127.0.0.1";
    private static final int UNREACHABLE_PORT = 1;
    private static final Duration REAL_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration UNREACHABLE_TIMEOUT = Duration.ofMillis(500);

    private RiskRedisTestSupport() {
    }

    /** Holds the container so it starts on first use only. */
    private static final class Holder {
        private static final GenericContainer<?> CONTAINER =
                new GenericContainer<>(DockerImageName.parse(IMAGE)).withExposedPorts(REDIS_PORT);

        static {
            CONTAINER.start();
        }
    }

    /**
     * A connection factory for the shared Redis.
     *
     * @return a new factory
     */
    public static LettuceConnectionFactory connectionFactory() {
        return ready(Holder.CONTAINER.getHost(), Holder.CONTAINER.getMappedPort(REDIS_PORT), REAL_TIMEOUT);
    }

    /**
     * A connection factory for a port where nothing listens; it never starts the container.
     *
     * @return a new factory
     */
    public static LettuceConnectionFactory unreachableFactory() {
        return ready(UNREACHABLE_HOST, UNREACHABLE_PORT, UNREACHABLE_TIMEOUT);
    }

    private static LettuceConnectionFactory ready(String host, int port, Duration commandTimeout) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port),
                LettuceClientConfiguration.builder().commandTimeout(commandTimeout).build());
        factory.afterPropertiesSet();
        return factory;
    }
}