package com.trustguard.risk;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.trustguard.risk.domain.ActorState;
import com.trustguard.risk.repository.PostgresActorStateRepository;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.error.ActorStateBuildException;
import com.trustguard.shared.error.TransactionRequiredException;
import com.trustguard.tenant.context.TenantContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-013b AC 7 and Rulings 202, 203 against a real PostgreSQL with the migrations, connected as trustguard_app. The
 * repository is called inside a transaction with the tenant context in the holder, exactly as the rebuild service
 * does it; the service itself is ActorStateRebuildServiceIntegrationTest.
 */
class PostgresActorStateRepositoryIntegrationTest extends RiskIntegrationTestBase {

    private static final Duration TIMEOUT = Duration.ofMillis(1234);
    private static final String SHOW_TIMEOUT = "SELECT current_setting('statement_timeout')";

    @Autowired
    private PostgresActorStateRepository repository;

    private static ActorId newActor() {
        return new ActorId("actor-" + UUID.randomUUID());
    }

    @Test
    void a_state_inserted_at_version_zero_is_read_back_equal() {
        Seeded owner = seed();
        ActorId actor = newActor();
        ActorState state = ActorStateSamples.sample(0);

        boolean inserted = inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, state, -1));
        Optional<ActorState> read = inTenantTransaction(contextOf(owner),
                () -> repository.find(owner.tenantId(), actor));

        assertThat(inserted).isTrue();
        assertThat(read).contains(state);
    }

    @Test
    void a_second_insert_for_the_same_actor_returns_false_and_keeps_the_row() {
        Seeded owner = seed();
        ActorId actor = newActor();
        ActorState first = ActorStateSamples.stateA(0);
        inTenantTransaction(contextOf(owner), () -> repository.upsert(owner.tenantId(), actor, first, -1));

        boolean again = inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, ActorStateSamples.stateB(0), -1));

        assertThat(again).isFalse();
        assertThat(inTenantTransaction(contextOf(owner), () -> repository.find(owner.tenantId(), actor)))
                .contains(first);
    }

    @Test
    void an_update_succeeds_only_when_the_stored_version_is_the_expected_one() {
        Seeded owner = seed();
        ActorId actor = newActor();
        inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, ActorStateSamples.stateA(0), -1));

        boolean updated = inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, ActorStateSamples.stateB(1), 0));
        boolean stale = inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, ActorStateSamples.stateA(1), 0));

        assertThat(updated).isTrue();
        assertThat(stale).isFalse();
        assertThat(inTenantTransaction(contextOf(owner), () -> repository.find(owner.tenantId(), actor)))
                .contains(ActorStateSamples.stateB(1));
    }

    @Test
    void an_update_of_a_row_that_does_not_exist_returns_false() {
        Seeded owner = seed();

        boolean updated = inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), newActor(), ActorStateSamples.sample(1), 0));

        assertThat(updated).isFalse();
    }

    @Test
    void versions_that_do_not_fit_the_expected_version_are_rejected_before_any_statement() {
        Seeded owner = seed();
        ActorId actor = newActor();

        assertThatThrownBy(() -> inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, ActorStateSamples.sample(1), -1)))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, ActorStateSamples.sample(5), 0)))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inTenantTransaction(contextOf(owner),
                () -> repository.upsert(owner.tenantId(), actor, ActorStateSamples.sample(0), -2)))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void find_returns_empty_when_there_is_no_row() {
        Seeded owner = seed();

        assertThat(inTenantTransaction(contextOf(owner), () -> repository.find(owner.tenantId(), newActor())))
                .isEmpty();
    }

    @Test
    void the_same_actor_id_in_two_tenants_gives_two_separate_rows() {
        Seeded tenantA = seed();
        Seeded tenantB = seed();
        ActorId actor = newActor();
        inTenantTransaction(contextOf(tenantA),
                () -> repository.upsert(tenantA.tenantId(), actor, ActorStateSamples.stateA(0), -1));

        Optional<ActorState> seenByB = inTenantTransaction(contextOf(tenantB),
                () -> repository.find(tenantB.tenantId(), actor));
        boolean insertedByB = inTenantTransaction(contextOf(tenantB),
                () -> repository.upsert(tenantB.tenantId(), actor, ActorStateSamples.stateB(0), -1));

        assertThat(seenByB).isEmpty();
        assertThat(insertedByB).isTrue();
        assertThat(inTenantTransaction(contextOf(tenantA), () -> repository.find(tenantA.tenantId(), actor)))
                .contains(ActorStateSamples.stateA(0));
        assertThat(countRows(tenantA.tenantId(), actor)).isEqualTo(1);
        assertThat(countRows(tenantB.tenantId(), actor)).isEqualTo(1);
    }

    @Test
    void row_level_security_bites_for_the_application_role_without_a_tenant_setting() {
        Seeded owner = seed();
        ActorId actor = newActor();
        insertRow(owner.tenantId(), actor, ActorStateSamples.sample(0));
        JdbcTemplate app = new JdbcTemplate(dataSource);

        Integer superuserSees = SUPERUSER.queryForObject("SELECT count(*) FROM actor_state WHERE actor_id = ?",
                Integer.class, actor.value());
        Integer appSeesWithoutTenant = app.queryForObject("SELECT count(*) FROM actor_state WHERE actor_id = ?",
                Integer.class, actor.value());

        assertThat(superuserSees).isEqualTo(1);
        assertThat(appSeesWithoutTenant).isZero();
    }

    @Test
    void row_level_security_hides_the_rows_of_another_tenant_even_without_the_explicit_filter() {
        Seeded tenantA = seed();
        Seeded tenantB = seed();
        ActorId actor = newActor();
        insertRow(tenantA.tenantId(), actor, ActorStateSamples.stateA(0));
        insertRow(tenantB.tenantId(), actor, ActorStateSamples.stateB(0));

        Integer seenInA = inTenantTransaction(contextOf(tenantA), () -> new JdbcTemplate(dataSource)
                .queryForObject("SELECT count(*) FROM actor_state WHERE actor_id = ?", Integer.class, actor.value()));

        assertThat(seenInA).isEqualTo(1);
    }

    @Test
    void a_call_without_a_transaction_is_refused() {
        Seeded owner = seed();
        TenantContextHolder.set(contextOf(owner));

        assertThatThrownBy(() -> repository.find(owner.tenantId(), newActor()))
                .isInstanceOf(TransactionRequiredException.class);
    }

    @Test
    void a_call_without_a_tenant_context_is_refused_with_a_fixed_message() {
        Seeded owner = seed();
        TransactionTemplate template = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> template.execute(status -> repository.find(owner.tenantId(), newActor())))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class).hasMessageNotContaining(owner.tenantId().value());
    }

    @Test
    void a_context_of_another_tenant_is_refused_and_never_reads_as_no_history() {
        Seeded tenantA = seed();
        Seeded tenantB = seed();
        ActorId actor = newActor();
        insertRow(tenantA.tenantId(), actor, ActorStateSamples.sample(0));

        assertThatThrownBy(() -> inTenantTransaction(contextOf(tenantB),
                () -> repository.find(tenantA.tenantId(), actor))).isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> inTenantTransaction(contextOf(tenantB),
                () -> repository.upsert(tenantA.tenantId(), actor, ActorStateSamples.sample(1), 0)))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void a_row_with_a_null_flag_is_a_build_exception_that_names_a_field_and_no_value() {
        Seeded owner = seed();
        ActorId actor = newActor();
        insertRowWithFlags(owner.tenantId(), actor, ActorStateSamples.sample(0), "{a,NULL}");

        assertThatThrownBy(() -> inTenantTransaction(contextOf(owner), () -> repository.find(owner.tenantId(), actor)))
                .isInstanceOf(ActorStateBuildException.class)
                .hasMessageContaining("suspicionFlags")
                .hasMessageNotContaining(actor.value());
    }

    @Test
    void the_statement_timeout_applies_inside_the_transaction_and_is_gone_after_it() {
        Seeded owner = seed();
        ActorId actor = newActor();
        JdbcTemplate app = new JdbcTemplate(dataSource);

        String inside = inTenantTransaction(contextOf(owner), () -> {
            repository.find(owner.tenantId(), actor, TIMEOUT);
            return app.queryForObject(SHOW_TIMEOUT, String.class);
        });
        String after = app.queryForObject(SHOW_TIMEOUT, String.class);

        assertThat(inside).isEqualTo("1234ms");
        assertThat(after).isNotEqualTo("1234ms");
    }
}
