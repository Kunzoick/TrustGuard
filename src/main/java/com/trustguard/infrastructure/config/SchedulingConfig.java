package com.trustguard.infrastructure.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.trustguard.infrastructure.messaging.OutboxPollerProperties;

/**
 * Turns scheduling on (Ruling 149) and builds the one scheduler. A single thread is enough: a fixed-delay task
 * never overlaps itself. On shutdown the scheduler waits up to 60 seconds for the running batch (Rule 9.9), and the
 * poller properties validator keeps one batch within that time. The prefix keeps the thread in the "async-" family
 * of Rule 3.2. The pool is a third executor on purpose: ThreadPoolTaskExecutor cannot run fixed-delay tasks.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(OutboxPollerProperties.class)
public class SchedulingConfig {

    /** The bean name Spring's scheduling support looks up by convention. */
    public static final String TASK_SCHEDULER_BEAN_NAME = "taskScheduler";

    private static final int POOL_SIZE = 1;
    private static final String THREAD_PREFIX = "async-scheduler-";
    private static final int AWAIT_TERMINATION_SECONDS = 60;

    /**
     * Builds the scheduler.
     *
     * @return a single-thread scheduler that waits for the running task on shutdown
     */
    @Bean(TASK_SCHEDULER_BEAN_NAME)
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(POOL_SIZE);
        scheduler.setThreadNamePrefix(THREAD_PREFIX);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}