package com.trustguard.infrastructure.messaging;
import java.time.Duration;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One singleton Redis container for the B-011d tests (the same image tag as SignalsRedisIntegrationTestBase,
 * which a plain test of this package cannot reach). It starts on first use only. Connection factories are created
 * ready to use; the caller destroys them.
 */
public class RedisTestSupport {
    private static final String IMAGE = "redis:7.4-alpine";
    private static final int REDIS_PORT = 6379;
    private static final String UNREACHABLE_HOST = "127.0.0.1";
    private static final int UNREACHABLE_PORT = 1;
    private static final Duration REAL_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration UNREACHABLE_TIMEOUT = Duration.ofMillis(500);

    private RedisTestSupport(){}

    //holds the container so it starts on the first use only
    private static final class Holder{
        private static final GenericContainer<?> CONTAINER=
                new GenericContainer<>(DockerImageName.parse(IMAGE)).withExposedPorts(REDIS_PORT);
        static {
            CONTAINER.start();
        }
    }
    //A connectioin factory for the shared redis
    public static LettuceConnectionFactory connectionFactory(){
        return ready(Holder.CONTAINER.getHost(), Holder.CONTAINER.getMappedPort(REDIS_PORT), REAL_TIMEOUT);
    }
    //A connection factory for a port where nothing listens
    public static LettuceConnectionFactory unreachableFactory(){
        return ready(UNREACHABLE_HOST, UNREACHABLE_PORT, UNREACHABLE_TIMEOUT);
    }
    private static LettuceConnectionFactory ready(String host, int port, Duration commandTimeout){
        LettuceConnectionFactory factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port),
                LettuceClientConfiguration.builder().commandTimeout(commandTimeout).build());
        factory.afterPropertiesSet();
        return factory;
    }
}
