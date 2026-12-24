package com.trustguard.risk.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.trustguard.shared.error.ActorStateBuildException;

/**
 * The actor state of Rule 8.3 plus state_version (Rules 8.3 and 8.4, Ruling 181). Validated at construction. The
 * hash form is what Redis stores: scores as plain decimal text with four decimals, integers as decimal text,
 * last_seen_at as ISO-8601, the flags comma-joined, state_version as text.
 *
 * <p>stateVersion is at most 2^53 - 1, because the Lua script of Ruling 182 compares versions as numbers (doubles).
 * Validation messages name the field and never contain a value, so a damaged hash cannot leak data into a log.
 *
 * @param stateVersion       the optimistic concurrency counter (Rule 8.4), at least 0
 * @param behavioralTrust    0 to 1, at most four decimals
 * @param deviceFamiliarity  0 to 1, at most four decimals
 * @param velocity1s         requests in the last second, at least 0
 * @param velocity10s        requests in the last ten seconds, at least 0
 * @param velocity1h         requests in the last hour, at least 0
 * @param distinctIp7d       distinct IP addresses in seven days, at least 0
 * @param lastSeenAt         when the actor was last seen
 * @param suspicionFlags     at most 32 flags, each non-blank, without a comma, at most 64 characters
 */
public record ActorState(long stateVersion, BigDecimal behavioralTrust, BigDecimal deviceFamiliarity,
                         int velocity1s, int velocity10s, int velocity1h, int distinctIp7d, Instant lastSeenAt,
                         List<String> suspicionFlags) {

    /** Hash field of the optimistic concurrency counter. */
    public static final String FIELD_STATE_VERSION = "state_version";
    /** Hash field of the behavioral trust score. */
    public static final String FIELD_BEHAVIORAL_TRUST = "behavioral_trust";
    /** Hash field of the one-second velocity. */
    public static final String FIELD_VELOCITY_1S = "velocity_1s";
    /** Hash field of the ten-second velocity. */
    public static final String FIELD_VELOCITY_10S = "velocity_10s";
    /** Hash field of the one-hour velocity. */
    public static final String FIELD_VELOCITY_1H = "velocity_1h";
    /** Hash field of the distinct IP count. */
    public static final String FIELD_DISTINCT_IP_7D = "distinct_ip_7d";
    /** Hash field of the last seen time. */
    public static final String FIELD_LAST_SEEN_AT = "last_seen_at";
    /** Hash field of the device familiarity score. */
    public static final String FIELD_DEVICE_FAMILIARITY = "device_familiarity";
    /** Hash field of the suspicion flags. */
    public static final String FIELD_SUSPICION_FLAGS = "suspicion_flags";
    /** The largest state version; the Lua script compares versions as doubles. */
    public static final long MAX_STATE_VERSION = 9_007_199_254_740_991L;

    private static final int SCORE_SCALE = 4;
    private static final int MAX_FLAGS = 32;
    private static final int MAX_FLAG_LENGTH = 64;
    private static final String FLAG_SEPARATOR = ",";

    /** Validates every field and normalizes the scores to four decimals. */
    public ActorState {
        if (stateVersion < 0 || stateVersion > MAX_STATE_VERSION) {
            throw invalid("stateVersion");
        }
        behavioralTrust = score(behavioralTrust, "behavioralTrust");
        deviceFamiliarity = score(deviceFamiliarity, "deviceFamiliarity");
        if (velocity1s < 0) {
            throw invalid("velocity1s");
        }
        if (velocity10s < 0) {
            throw invalid("velocity10s");
        }
        if (velocity1h < 0) {
            throw invalid("velocity1h");
        }
        if (distinctIp7d < 0) {
            throw invalid("distinctIp7d");
        }
        if (lastSeenAt == null) {
            throw invalid("lastSeenAt");
        }
        suspicionFlags = flags(suspicionFlags);
    }

    /**
     * The flags as an immutable list.
     *
     * @return an unmodifiable list
     */
    @Override
    public List<String> suspicionFlags() {
        return List.copyOf(suspicionFlags);
    }

    /**
     * A new builder with the defaults: version 0, counters 0, no flags.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * A builder that starts from this state.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        return new Builder().stateVersion(stateVersion).behavioralTrust(behavioralTrust)
                .deviceFamiliarity(deviceFamiliarity).velocity1s(velocity1s).velocity10s(velocity10s)
                .velocity1h(velocity1h).distinctIp7d(distinctIp7d).lastSeenAt(lastSeenAt)
                .suspicionFlags(suspicionFlags);
    }

    /**
     * The hash form that is written to Redis.
     *
     * @return all nine fields and the version, as text, in a stable order
     */
    public Map<String, String> toHash() {
        Map<String, String> hash = new LinkedHashMap<>();
        hash.put(FIELD_STATE_VERSION, Long.toString(stateVersion));
        hash.put(FIELD_BEHAVIORAL_TRUST, behavioralTrust.toPlainString());
        hash.put(FIELD_VELOCITY_1S, Integer.toString(velocity1s));
        hash.put(FIELD_VELOCITY_10S, Integer.toString(velocity10s));
        hash.put(FIELD_VELOCITY_1H, Integer.toString(velocity1h));
        hash.put(FIELD_DISTINCT_IP_7D, Integer.toString(distinctIp7d));
        hash.put(FIELD_LAST_SEEN_AT, lastSeenAt.toString());
        hash.put(FIELD_DEVICE_FAMILIARITY, deviceFamiliarity.toPlainString());
        hash.put(FIELD_SUSPICION_FLAGS, String.join(FLAG_SEPARATOR, suspicionFlags));
        return hash;
    }

    /**
     * Reads a hash back into a state.
     *
     * @param hash the field map from Redis
     * @return the state
     * @throws ActorStateBuildException if a field is missing, damaged or out of range; the message names the
     *                                  field only
     */
    public static ActorState fromHash(Map<String, String> hash) {
        Objects.requireNonNull(hash, "hash");
        try {
            return builder().stateVersion(longOf(hash, FIELD_STATE_VERSION))
                    .behavioralTrust(decimalOf(hash, FIELD_BEHAVIORAL_TRUST))
                    .deviceFamiliarity(decimalOf(hash, FIELD_DEVICE_FAMILIARITY))
                    .velocity1s(intOf(hash, FIELD_VELOCITY_1S)).velocity10s(intOf(hash, FIELD_VELOCITY_10S))
                    .velocity1h(intOf(hash, FIELD_VELOCITY_1H)).distinctIp7d(intOf(hash, FIELD_DISTINCT_IP_7D))
                    .lastSeenAt(instantOf(hash, FIELD_LAST_SEEN_AT))
                    .suspicionFlags(flagsOf(hash, FIELD_SUSPICION_FLAGS)).build();
        } catch (IllegalArgumentException ex) {
            // Every message in this class is fixed text with a field name, so it is safe to pass on.
            throw new ActorStateBuildException("Actor state hash is invalid: " + ex.getMessage());
        }
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException(field + " is invalid.");
    }

    private static IllegalArgumentException damaged(String field) {
        return new IllegalArgumentException(field + " is missing or damaged.");
    }

    private static BigDecimal score(BigDecimal value, String field) {
        if (value == null || value.scale() > SCORE_SCALE || value.compareTo(BigDecimal.ZERO) < 0
                || value.compareTo(BigDecimal.ONE) > 0) {
            throw invalid(field);
        }
        return value.setScale(SCORE_SCALE, java.math.RoundingMode.UNNECESSARY);
    }

    private static List<String> flags(List<String> flags) {
        if (flags == null || flags.size() > MAX_FLAGS) {
            throw invalid("suspicionFlags");
        }
        for (String flag : flags) {
            if (flag == null || flag.isBlank() || flag.contains(FLAG_SEPARATOR) || flag.length() > MAX_FLAG_LENGTH) {
                throw invalid("suspicionFlags");
            }
        }
        return List.copyOf(flags);
    }

    private static String text(Map<String, String> hash, String field) {
        String value = hash.get(field);
        if (value == null) {
            throw damaged(field);
        }
        return value;
    }

    private static long longOf(Map<String, String> hash, String field) {
        try {
            return Long.parseLong(text(hash, field));
        } catch (NumberFormatException ex) {
            throw damaged(field);
        }
    }

    private static int intOf(Map<String, String> hash, String field) {
        try {
            return Integer.parseInt(text(hash, field));
        } catch (NumberFormatException ex) {
            throw damaged(field);
        }
    }

    private static BigDecimal decimalOf(Map<String, String> hash, String field) {
        try {
            return new BigDecimal(text(hash, field));
        } catch (NumberFormatException ex) {
            throw damaged(field);
        }
    }

    private static Instant instantOf(Map<String, String> hash, String field) {
        try {
            return Instant.parse(text(hash, field));
        } catch (DateTimeParseException ex) {
            throw damaged(field);
        }
    }

    private static List<String> flagsOf(Map<String, String> hash, String field) {
        String text = text(hash, field);
        return text.isEmpty() ? List.of() : Arrays.asList(text.split(FLAG_SEPARATOR, -1));
    }

    /** Builds an {@link ActorState}; the flag list is copied on the way in (Rule 17.6). */
    public static final class Builder {
        private long stateVersion;
        private BigDecimal behavioralTrust;
        private BigDecimal deviceFamiliarity;
        private int velocity1s;
        private int velocity10s;
        private int velocity1h;
        private int distinctIp7d;
        private Instant lastSeenAt;
        private List<String> suspicionFlags = List.of();

        private Builder() {
        }

        /**
         * Sets the version.
         *
         * @param value the version
         * @return this builder
         */
        public Builder stateVersion(long value) {
            this.stateVersion = value;
            return this;
        }

        /**
         * Sets the behavioral trust.
         *
         * @param value the score
         * @return this builder
         */
        public Builder behavioralTrust(BigDecimal value) {
            this.behavioralTrust = value;
            return this;
        }

        /**
         * Sets the device familiarity.
         *
         * @param value the score
         * @return this builder
         */
        public Builder deviceFamiliarity(BigDecimal value) {
            this.deviceFamiliarity = value;
            return this;
        }

        /**
         * Sets the one-second velocity.
         *
         * @param value the count
         * @return this builder
         */
        public Builder velocity1s(int value) {
            this.velocity1s = value;
            return this;
        }

        /**
         * Sets the ten-second velocity.
         *
         * @param value the count
         * @return this builder
         */
        public Builder velocity10s(int value) {
            this.velocity10s = value;
            return this;
        }

        /**
         * Sets the one-hour velocity.
         *
         * @param value the count
         * @return this builder
         */
        public Builder velocity1h(int value) {
            this.velocity1h = value;
            return this;
        }

        /**
         * Sets the distinct IP count.
         *
         * @param value the count
         * @return this builder
         */
        public Builder distinctIp7d(int value) {
            this.distinctIp7d = value;
            return this;
        }

        /**
         * Sets the last seen time.
         *
         * @param value the instant
         * @return this builder
         */
        public Builder lastSeenAt(Instant value) {
            this.lastSeenAt = value;
            return this;
        }

        /**
         * Sets the flags; the list is copied.
         *
         * @param value the flags
         * @return this builder
         */
        public Builder suspicionFlags(List<String> value) {
            this.suspicionFlags = value == null ? null : List.copyOf(value);
            return this;
        }

        /**
         * Builds and validates the state.
         *
         * @return the state
         * @throws IllegalArgumentException if a field is invalid
         */
        public ActorState build() {
            return new ActorState(stateVersion, behavioralTrust, deviceFamiliarity, velocity1s, velocity10s,
                    velocity1h, distinctIp7d, lastSeenAt, suspicionFlags);
        }
    }
}