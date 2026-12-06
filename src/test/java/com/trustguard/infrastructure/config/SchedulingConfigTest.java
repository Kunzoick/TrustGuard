package com.trustguard.infrastructure.config;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011b AC 5 (Ruling 149, Rule 9.9): the scheduler waits for the running batch on shutdown. */
class SchedulingConfigTest {

    private static final long TASK_MILLIS = 600;
    private static final long WAIT_SECONDS = 10;

    @Test
    @DisplayName("destroying the scheduler waits for the running task to finish")
    void shutdownWaitsForTheRunningTask() throws Exception {
        ThreadPoolTaskScheduler scheduler = new SchedulingConfig().taskScheduler();
        scheduler.initialize();
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean();
        scheduler.schedule(() -> {
            started.countDown();
            try {
                Thread.sleep(TASK_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            finished.set(true);
        }, Instant.now());
        assertThat(started.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

        scheduler.destroy();

        assertThat(finished).isTrue();
    }

    @Test
    @DisplayName("the scheduler has a core pool of one thread, the async- prefix and the conventional bean name")
    void theSchedulerHasOneThreadAndTheAsyncFamilyPrefix() {
        ThreadPoolTaskScheduler scheduler = new SchedulingConfig().taskScheduler();
        scheduler.initialize();
        try {
            assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(1);
            assertThat(scheduler.getThreadNamePrefix()).isEqualTo("async-scheduler-");
            assertThat(SchedulingConfig.TASK_SCHEDULER_BEAN_NAME).isEqualTo("taskScheduler");
        } finally {
            scheduler.destroy();
        }
    }
}