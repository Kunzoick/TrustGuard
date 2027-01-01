package com.trustguard.ratelimit.velocity;
/**
 * Counts events per actor inside a sliding time window (Rule 8.6). The risk code asks "how many logins did this actor
 * make in the last 10 minutes?" through this interface only; which storage sits behind it (memory now, Redis in V2)
 * is chosen by configuration (Ruling 221) and no caller changes.
 *
 * <p>The interface has exactly the two methods of Rule 8.6. Both take the same four values, all checked the same way
 * (Ruling 215): tenantId and actorId must not be blank and at most 256 characters, eventType must not be blank and at
 * most 64 characters, windowSeconds must be from 1 to 86,400. Anything else raises an IllegalArgumentException with a
 * fixed message that never contains the value. The signature stays Strings, as in the Contract.
 */
public interface VelocityCounter {
    /**
     * Records one event now and returns how many events of this actor and type are inside the window, including this 1.
     * Returns 0 if the counter could not track the event(a memory limit was reached): the caller must treat 0
     * as unknown, never as no events
     */
    int increment(String tenantId, String actorId, String eventType, int windowSeconds);

    // Returns how many events of this actor and type are inside the window now. Changes nothing, and never creates
    //a counter for an unknown key
    int count(String tenantId, String actorId, String eventType, int windowSeconds);
}

