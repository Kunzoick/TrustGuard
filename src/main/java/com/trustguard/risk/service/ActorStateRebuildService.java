package com.trustguard.risk.service;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.trustguard.risk.domain.ActorState;
import com.trustguard.risk.repository.PostgresActorStateRepository;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.ScoringTimeoutException;

/**
 * The transactional door to the PostgreSQL actor state (Ruling 194). The method is a method-level transactional
 * method of a class named *Service, so TenantRlsAspect sets app.tenant_id on the transaction (Rule 4.1 Layer 4) from
 * the TenantContext that the caller put in the holder. It is its own bean on purpose: the cold-start service calls
 * it through the proxy. A call from a method of the same class would skip the proxy, and row level security would
 * then hide every row.
 *
 * <p>Ruling 209: the method takes an ABSOLUTE deadline (System.nanoTime), not a duration. The statement timeout is
 * computed INSIDE the transaction, after the connection was acquired, so the time spent waiting for a pooled
 * connection (up to the Hikari connection timeout of 3 s, Rule 8.8) is already deducted. A deadline that has passed
 * throws ScoringTimeoutException before any statement runs.
 */
@Service
public class ActorStateRebuildService {
    private static final String MESSAGE_DEADLINE_PASSED= "The deadline for the PostgreSQL read has passed.";
    private final PostgresActorStateRepository repository;

    //creates the service
    public ActorStateRebuildService(PostgresActorStateRepository repository){
        this.repository= Objects.requireNonNull(repository, "repository");
    }
    /*
    Reads the row of one actor in a read-only transaction whose statements end at the deadline. Throws
    ScoringTimeoutException if the deadline has passed,
    a Spring data access exception on a db failure & ActorStateException
    on a damaged row.
     */
    @Transactional(readOnly = true)
    public Optional<ActorState> read(TenantId tenantId, ActorId actorId, long deadlineNanos){
        long left= deadlineNanos - System.nanoTime();
        if(left <= 0){
            throw new ScoringTimeoutException(MESSAGE_DEADLINE_PASSED);
        }
        return repository.find(tenantId, actorId, Duration.ofNanos(left));
    }
}
