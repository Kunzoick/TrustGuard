package com.trustguard.risk;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import com.trustguard.risk.domain.ActorState;

/** Sample states of the B-013a tests. State A and state B have correlated fields, so a mixed read is visible. */
public final class ActorStateSamples {

    /** A fixed last seen time. */
    public static final Instant LAST_SEEN = Instant.parse("2026-12-23T12:00:00Z");

    private ActorStateSamples() {
    }

    /**
     * A valid state.
     *
     * @param version the version
     * @return a state
     */
    public static ActorState sample(long version) {
        return ActorState.builder().stateVersion(version).behavioralTrust(new BigDecimal("0.8700"))
                .deviceFamiliarity(new BigDecimal("0.7200")).velocity1s(3).velocity10s(15).velocity1h(42)
                .distinctIp7d(2).lastSeenAt(LAST_SEEN).suspicionFlags(List.of("unusual_hour", "datacenter_ip"))
                .build();
    }

    /**
     * State A: low scores, small counters, flag "a".
     *
     * @param version the version
     * @return a state
     */
    public static ActorState stateA(long version) {
        return ActorState.builder().stateVersion(version).behavioralTrust(new BigDecimal("0.1000"))
                .deviceFamiliarity(new BigDecimal("0.1000")).velocity1s(1).velocity10s(10).velocity1h(100)
                .distinctIp7d(1).lastSeenAt(LAST_SEEN).suspicionFlags(List.of("a")).build();
    }

    /**
     * State B: high scores, large counters, flag "b".
     *
     * @param version the version
     * @return a state
     */
    public static ActorState stateB(long version) {
        return ActorState.builder().stateVersion(version).behavioralTrust(new BigDecimal("0.9000"))
                .deviceFamiliarity(new BigDecimal("0.9000")).velocity1s(9).velocity10s(90).velocity1h(900)
                .distinctIp7d(9).lastSeenAt(LAST_SEEN).suspicionFlags(List.of("b")).build();
    }

    /**
     * Whether the fields of a state all belong to state A or all to state B.
     *
     * @param state the state read
     * @return true if it is exactly A or exactly B apart from the version
     */
    public static boolean isConsistent(ActorState state) {
        ActorState a = stateA(state.stateVersion());
        ActorState b = stateB(state.stateVersion());
        return state.equals(a) || state.equals(b);
    }
}