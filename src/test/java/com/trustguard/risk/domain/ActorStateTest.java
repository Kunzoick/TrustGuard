package com.trustguard.risk.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.trustguard.risk.ActorStateSamples;
import com.trustguard.shared.error.ActorStateBuildException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B-013a AC 2 (Rule 8.3, Ruling 181): validation and the hash form. */
class ActorStateTest {

    private static final String SECRET = "SECRET-VALUE";

    private static ActorState.Builder base() {
        return ActorStateSamples.sample(1).toBuilder();
    }

    @Test
    @DisplayName("the hash form holds the nine fields and the version, scores with four decimals")
    void theHashForm() {
        Map<String, String> hash = ActorStateSamples.sample(7).toHash();

        assertThat(hash).containsOnlyKeys("state_version", "behavioral_trust", "velocity_1s", "velocity_10s",
                "velocity_1h", "distinct_ip_7d", "last_seen_at", "device_familiarity", "suspicion_flags");
        assertThat(hash).containsEntry("state_version", "7").containsEntry("behavioral_trust", "0.8700")
                .containsEntry("device_familiarity", "0.7200").containsEntry("velocity_1s", "3")
                .containsEntry("last_seen_at", "2026-12-23T12:00:00Z")
                .containsEntry("suspicion_flags", "unusual_hour,datacenter_ip");
    }

    @Test
    @DisplayName("a state survives the round trip to the hash form and back, with and without flags")
    void theRoundTrip() {
        ActorState withFlags = ActorStateSamples.sample(3);
        ActorState withoutFlags = base().suspicionFlags(List.of()).build();

        assertThat(ActorState.fromHash(withFlags.toHash())).isEqualTo(withFlags);
        assertThat(ActorState.fromHash(withoutFlags.toHash())).isEqualTo(withoutFlags);
        assertThat(withoutFlags.toHash()).containsEntry("suspicion_flags", "");
    }

    @Test
    @DisplayName("scores are normalized to four decimals, so equal values are equal records")
    void scoresAreNormalized() {
        ActorState one = base().behavioralTrust(new BigDecimal("0.5")).build();
        ActorState two = base().behavioralTrust(new BigDecimal("0.5000")).build();

        assertThat(one).isEqualTo(two);
        assertThat(one.behavioralTrust().toPlainString()).isEqualTo("0.5000");
    }

    @Test
    @DisplayName("out-of-range numbers are rejected and the message names the field")
    void numbersAreValidated() {
        assertThatThrownBy(() -> base().stateVersion(-1).build()).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stateVersion");
        assertThatThrownBy(() -> base().stateVersion(ActorState.MAX_STATE_VERSION + 1).build())
                .hasMessageContaining("stateVersion");
        assertThatThrownBy(() -> base().behavioralTrust(new BigDecimal("1.0001")).build())
                .hasMessageContaining("behavioralTrust");
        assertThatThrownBy(() -> base().behavioralTrust(new BigDecimal("-0.0001")).build())
                .hasMessageContaining("behavioralTrust");
        assertThatThrownBy(() -> base().behavioralTrust(new BigDecimal("0.12345")).build())
                .hasMessageContaining("behavioralTrust");
        assertThatThrownBy(() -> base().behavioralTrust(null).build()).hasMessageContaining("behavioralTrust");
        assertThatThrownBy(() -> base().deviceFamiliarity(new BigDecimal("2")).build())
                .hasMessageContaining("deviceFamiliarity");
        assertThatThrownBy(() -> base().velocity1s(-1).build()).hasMessageContaining("velocity1s");
        assertThatThrownBy(() -> base().velocity10s(-1).build()).hasMessageContaining("velocity10s");
        assertThatThrownBy(() -> base().velocity1h(-1).build()).hasMessageContaining("velocity1h");
        assertThatThrownBy(() -> base().distinctIp7d(-1).build()).hasMessageContaining("distinctIp7d");
        assertThatThrownBy(() -> base().lastSeenAt(null).build()).hasMessageContaining("lastSeenAt");
    }

    @Test
    @DisplayName("the limits themselves are accepted")
    void theLimitsAreAccepted() {
        ActorState low = base().behavioralTrust(BigDecimal.ZERO).deviceFamiliarity(BigDecimal.ZERO).stateVersion(0)
                .build();
        ActorState high = base().behavioralTrust(BigDecimal.ONE).deviceFamiliarity(BigDecimal.ONE)
                .stateVersion(ActorState.MAX_STATE_VERSION).build();

        assertThat(low.stateVersion()).isZero();
        assertThat(high.stateVersion()).isEqualTo(ActorState.MAX_STATE_VERSION);
    }

    @Test
    @DisplayName("flags: 32 entries of 64 characters are accepted; 33, a comma, a blank or 65 characters are not")
    void flagsAreValidated() {
        List<String> thirtyTwo = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            thirtyTwo.add("f" + i);
        }
        List<String> thirtyThree = new ArrayList<>(thirtyTwo);
        thirtyThree.add("extra");

        assertThat(base().suspicionFlags(thirtyTwo).build().suspicionFlags()).hasSize(32);
        assertThat(base().suspicionFlags(List.of("x".repeat(64))).build()).isNotNull();
        assertThatThrownBy(() -> base().suspicionFlags(thirtyThree).build()).hasMessageContaining("suspicionFlags");
        assertThatThrownBy(() -> base().suspicionFlags(List.of("a,b")).build())
                .hasMessageContaining("suspicionFlags");
        assertThatThrownBy(() -> base().suspicionFlags(List.of("  ")).build())
                .hasMessageContaining("suspicionFlags");
        assertThatThrownBy(() -> base().suspicionFlags(List.of("x".repeat(65))).build())
                .hasMessageContaining("suspicionFlags");
    }

    @Test
    @DisplayName("the flag list cannot be changed from outside")
    void theFlagListIsImmutable() {
        List<String> source = new ArrayList<>(List.of("a"));
        ActorState state = base().suspicionFlags(source).build();
        source.add("b");

        assertThat(state.suspicionFlags()).containsExactly("a");
        assertThatThrownBy(() -> state.suspicionFlags().add("c")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("a missing hash field throws ActorStateBuildException naming the field")
    void aMissingFieldIsNamed() {
        Map<String, String> hash = new HashMap<>(ActorStateSamples.sample(1).toHash());
        hash.remove("velocity_10s");

        assertThatThrownBy(() -> ActorState.fromHash(hash)).isInstanceOf(ActorStateBuildException.class)
                .hasMessageContaining("velocity_10s");
    }

    @Test
    @DisplayName("a damaged value throws ActorStateBuildException naming the field and never showing the value")
    void aDamagedValueIsNotEchoed() {
        for (String field : List.of("state_version", "behavioral_trust", "device_familiarity", "velocity_1s",
                "velocity_10s", "velocity_1h", "distinct_ip_7d", "last_seen_at")) {
            Map<String, String> hash = new HashMap<>(ActorStateSamples.sample(1).toHash());
            hash.put(field, SECRET);

            assertThatThrownBy(() -> ActorState.fromHash(hash)).as(field)
                    .isInstanceOf(ActorStateBuildException.class).hasMessageContaining(field)
                    .hasMessageNotContaining(SECRET);
        }
    }

    @Test
    @DisplayName("an out-of-range stored score throws ActorStateBuildException naming the field")
    void anOutOfRangeStoredScoreIsRejected() {
        Map<String, String> hash = new HashMap<>(ActorStateSamples.sample(1).toHash());
        hash.put("behavioral_trust", "1.5");

        assertThatThrownBy(() -> ActorState.fromHash(hash)).isInstanceOf(ActorStateBuildException.class)
                .hasMessageContaining("behavioralTrust").hasMessageNotContaining("1.5");
    }

    @Test
    @DisplayName("the last seen time keeps its nanoseconds in the round trip")
    void nanosecondsSurvive() {
        Instant precise = Instant.parse("2026-12-23T12:00:00.123456789Z");
        ActorState state = base().lastSeenAt(precise).build();

        assertThat(ActorState.fromHash(state.toHash()).lastSeenAt()).isEqualTo(precise);
    }
}