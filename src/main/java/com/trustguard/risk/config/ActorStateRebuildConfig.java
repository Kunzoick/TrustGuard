package com.trustguard.risk.config;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;

/**
 * The executor and the retry of the cold-start rebuild (Rulings 190 to 192, 199, 210; Rules 3.2, 9.7).
 *
 * <p>Executor actorRebuildExecutor (Ruling 192): core = max = 8 and a queue of 8, so all eight threads really start
 * when work arrives and at most 16 rebuilds are queued or running; the next one is rejected (AbortPolicy) and the
 * caller reports DEGRADED. A third pool is a deviation from Rule 3.2 that ADR-011 (pending) covers. It is neither
 * the scoring pool (a scoring thread that waits for a task of its own pool can starve it) nor the async pool (its
 * CallerRunsPolicy would run a rebuild on the request thread, past the budget). Idle threads end after a minute.
 * On shutdown it waits for running tasks for at most ten seconds (Rule 9.9, decision D8).
 *
 * <p>Retry postgres-actor-rebuild (Rulings 199 and 210, Rule 9.7): two attempts, no wait, built in code and used
 * programmatically (no annotation). The classification rule, applied to the whole cause chain:
 * <ol>
 *   <li>A statement timeout is never retried (the same load is still there). The test comes first, because Spring
 *       may translate a PostgreSQL timeout (SQLSTATE 57014, class 57) to a connection-style exception.</li>
 *   <li>A failure is transient only if the chain holds a SQLTransientConnectionException (what Hikari throws when no
 *       connection is free in time) or an SQLException with SQLSTATE 08001, 08003, 08006, 57P01 or 57P03.</li>
 *   <li>The Spring wrappers CannotGetJdbcConnectionException and CannotCreateTransactionException are retried only
 *       when their chain holds such a cause. A wrapper alone is not enough.</li>
 *   <li>Everything else is not retried: SQLNonTransientConnectionException, the rest of SQLSTATE class 08 (for
 *       example 08P01), an authentication failure (28P01), ActorStateBuildException and a rejected task.</li>
 * </ol>
 * The SQLSTATE list is UNVERIFIED against what pgjdbc really throws for each code; the test run settles it. The
 * budget rule for the second attempt (at least the connection timeout must remain) is in ActorStateColdStartService.
 */
@Configuration
public class ActorStateRebuildConfig {
    //The bean name of the rebuild executor
    public static final String EXECUTOR_BEAN_NAME = "actorRebuildExecutor";
    //The bean name of the rebuild retry
    public static final String RETRY_BEAN_NAME = "actorStateRebuildRetry";
    //The name of the retry in metrics and logs
    public static final String RETRY_NAME = "postgres-actor-rebuild";
    private static final int POOL_SIZE = 8;
    private static final int QUEUE_CAPACITY = 8;
    private static final int KEEP_ALIVE_SECONDS = 60;
    private static final int AWAIT_TERMINATION_SECONDS = 10;
    private static final String THREAD_PREFIX = "rebuild-";
    private static final int MAX_ATTEMPTS = 2;
    private static final long NO_WAIT_MILLIS = 0L;
    private static final int MAX_CAUSE_DEPTH = 16;
    private static final String SQLSTATE_QUERY_CANCELED = "57014";
    private static final Set<String> TRANSIENT_SQLSTATES = Set.of("08001", "08003", "08006", "57P01", "57P03");

    //The executor bean. Spring initializes it, so the factory method returns it unstarted.
    @Bean(name = EXECUTOR_BEAN_NAME)
    public ThreadPoolTaskExecutor actorRebuildExecutor(){
        return newExecutor();
    }
    //The retry bean
    @Bean(name = RETRY_BEAN_NAME)
    public Retry actorStateRebuildRetry(){
        return newRetry();
    }
    //builds an executor with the production shape. The caller must initialize it.
    public static ThreadPoolTaskExecutor newExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(POOL_SIZE);
        executor.setMaxPoolSize(POOL_SIZE);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setKeepAliveSeconds(KEEP_ALIVE_SECONDS);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setThreadNamePrefix(THREAD_PREFIX);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        return executor;
    }
    //builds the retry with the production values.
    public static Retry newRetry(){
        RetryConfig config= RetryConfig.custom().maxAttempts(MAX_ATTEMPTS)
                .intervalFunction(attempt -> NO_WAIT_MILLIS)
                .retryOnException(ActorStateRebuildConfig::isTransientConnectionFailure).build();
        return Retry.of(RETRY_NAME, config);
    }
    //True if the failure, or one of its causes, is a statement timeout
    public static boolean isStatementTimeout(Throwable failure){
        Throwable current= failure;
        for(int depth= 0; current != null && depth < MAX_CAUSE_DEPTH; depth++){
            if(current instanceof QueryTimeoutException || current instanceof SQLTimeoutException){
                return true;
            }
            if(current instanceof SQLException sql && SQLSTATE_QUERY_CANCELED.equals(sql.getSQLState())){
                return true;
            }
            current= current.getCause();
        }
        return false;
    }
    //True if the chain holds a transient connection failure and is not a statement timeout.
    public static boolean isTransientConnectionFailure(Throwable failure){
        if(isStatementTimeout(failure)){
            return false;
        }
        Throwable current= failure;
        for(int depth= 0; current != null && depth< MAX_CAUSE_DEPTH; depth++){
            if(current instanceof SQLTransientConnectionException){
                return true;
            }
            if(current instanceof SQLException sql &&
                    sql.getSQLState() != null && TRANSIENT_SQLSTATES.contains(sql.getSQLState())){
                return true;
            }
            current= current.getCause();
        }
        return false;
    }
}
