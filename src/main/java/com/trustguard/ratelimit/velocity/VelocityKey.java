package com.trustguard.ratelimit.velocity;
/**
 * The identity of one counter (Ruling 218). It is a record of its four parts and never a joined string, because a
 * joined string would let ("a:b", "c") collide with ("a", "b:c"). Counters for different windows of the same actor
 * are different keys.
 */
public record VelocityKey(String tenantId, String actorId, String eventType, int windowSeconds) {}
