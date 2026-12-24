package com.trustguard.risk.repository;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B-013a AC 1 (Rule 8.3, Ruling 180): the key format, key safety and the tenant-first signature. */
class ActorStateKeysTest {

    private static final TenantId TENANT_A = new TenantId("11111111-1111-4111-8111-111111111111");
    private static final TenantId TENANT_B = new TenantId("22222222-2222-4222-8222-222222222222");
    private static final List<String> TRICKY_ACTORS = List.of("user-1", "a:b", "a:signals", "a:", ":a", "{a}", "{", "}",
            "a b", " a", "a ", "\u00e9", "\u65e5\u672c\u8a9e", "a:actor:b", "a:lock:b",
            TENANT_B.value() + ":actor:x", "x:signals:signals", "\ud83d\ude00");

    @Test
    @DisplayName("the signals key is the tenant id, the actor segment, the actor id and the signals suffix")
    void theSignalsKeyFormat() {
        assertThat(ActorStateKeys.signals(TENANT_A, new ActorId("user-1")))
                .isEqualTo(TENANT_A.value() + ":actor:user-1:signals");
    }

    @Test
    @DisplayName("the lock key is the tenant id, the lock segment and the actor id")
    void theLockKeyFormat() {
        assertThat(ActorStateKeys.lock(TENANT_A, new ActorId("user-1"))).isEqualTo(TENANT_A.value() + ":lock:user-1");
    }

    @Test
    @DisplayName("actor ids with colons, braces, spaces and non-ASCII text give distinct keys")
    void trickyActorIdsGiveDistinctKeys() {
        Set<String> signals = new HashSet<>();
        Set<String> locks = new HashSet<>();
        for (String actor : TRICKY_ACTORS) {
            signals.add(ActorStateKeys.signals(TENANT_A, new ActorId(actor)));
            locks.add(ActorStateKeys.lock(TENANT_A, new ActorId(actor)));
        }

        assertThat(signals).hasSameSizeAs(TRICKY_ACTORS);
        assertThat(locks).hasSameSizeAs(TRICKY_ACTORS);
    }

    @Test
    @DisplayName("no key of one tenant equals a key of another, even when the actor id contains the other tenant")
    void noKeyOfOneTenantEqualsAKeyOfAnother() {
        List<String> keys = new ArrayList<>();
        for (TenantId tenant : List.of(TENANT_A, TENANT_B)) {
            for (String actor : TRICKY_ACTORS) {
                keys.add(ActorStateKeys.signals(tenant, new ActorId(actor)));
                keys.add(ActorStateKeys.lock(tenant, new ActorId(actor)));
            }
        }

        assertThat(new HashSet<>(keys)).hasSameSizeAs(keys);
    }

    @Test
    @DisplayName("every key starts with the tenant id and a colon")
    void everyKeyHasTheTenantPrefix() {
        for (String actor : TRICKY_ACTORS) {
            assertThat(ActorStateKeys.signals(TENANT_B, new ActorId(actor))).startsWith(TENANT_B.value() + ":");
            assertThat(ActorStateKeys.lock(TENANT_B, new ActorId(actor))).startsWith(TENANT_B.value() + ":");
        }
    }

    @Test
    @DisplayName("every public method takes the tenant id as its first parameter")
    void everyPublicMethodTakesTheTenantFirst() {
        for (Method method : ActorStateKeys.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers())) {
                assertThat(method.getParameterTypes()).isNotEmpty();
                assertThat(method.getParameterTypes()[0]).as(method.getName()).isEqualTo(TenantId.class);
            }
        }
    }

    @Test
    @DisplayName("a null tenant or actor is rejected")
    void nullArgumentsAreRejected() {
        assertThatThrownBy(() -> ActorStateKeys.signals(null, new ActorId("a")))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ActorStateKeys.signals(TENANT_A, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ActorStateKeys.lock(null, new ActorId("a")))
                .isInstanceOf(NullPointerException.class);
    }
}