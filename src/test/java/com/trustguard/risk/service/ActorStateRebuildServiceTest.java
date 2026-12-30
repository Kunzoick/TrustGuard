package com.trustguard.risk.service;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.trustguard.risk.ActorStateSamples;
import com.trustguard.risk.domain.ActorState;
import com.trustguard.risk.repository.PostgresActorStateRepository;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.ScoringTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B-013b Ruling 209: the rebuild service turns an ABSOLUTE deadline into the statement timeout. No Spring context and
 * no database: the repository is a mock, so this is the proof of the deadline arithmetic. The transaction and the
 * aspect are in ActorStateRebuildServiceIntegrationTest.
 */
class ActorStateRebuildServiceTest {

    private static final Duration TWO_SECONDS = Duration.ofSeconds(2);

    private final PostgresActorStateRepository repository = mock(PostgresActorStateRepository.class);
    private final ActorStateRebuildService service = new ActorStateRebuildService(repository);
    private final TenantId tenant = new TenantId(UUID.randomUUID().toString());
    private final ActorId actor = new ActorId("actor-1");

    @Test
    void a_deadline_in_the_past_throws_a_scoring_timeout_and_never_calls_the_repository() {
        long passed = System.nanoTime() - 1;

        assertThatThrownBy(() -> service.read(tenant, actor, passed)).isInstanceOf(ScoringTimeoutException.class);

        verifyNoInteractions(repository);
    }

    @Test
    void a_deadline_two_seconds_ahead_gives_a_statement_timeout_between_one_millisecond_and_two_seconds() {
        when(repository.find(eq(tenant), eq(actor), any(Duration.class))).thenReturn(Optional.empty());
        ArgumentCaptor<Duration> timeout = ArgumentCaptor.forClass(Duration.class);

        service.read(tenant, actor, System.nanoTime() + TWO_SECONDS.toNanos());

        verify(repository).find(eq(tenant), eq(actor), timeout.capture());
        assertThat(timeout.getValue()).isGreaterThanOrEqualTo(Duration.ofMillis(1)).isLessThanOrEqualTo(TWO_SECONDS);
    }

    @Test
    void the_state_of_the_repository_is_returned() {
        ActorState state = ActorStateSamples.sample(3);
        when(repository.find(eq(tenant), eq(actor), any(Duration.class))).thenReturn(Optional.of(state));

        assertThat(service.read(tenant, actor, System.nanoTime() + TWO_SECONDS.toNanos())).contains(state);
    }
}