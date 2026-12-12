package com.trustguard.shared.error;

import com.trustguard.shared.enums.ErrorCode;

/**
 * A signal handler could not process a message (Rule 17.3, Rulings 104 and 156). The retryable flag tells the
 * consumer whether another attempt can help. The message is fixed text and carries no cause, so no payload or
 * credential reaches a log (Rule 14.7).
 */
public final class SignalHandlingException extends TrustGuardInfrastructureException {

    /**
     * Creates the exception.
     *
     * @param message   fixed text, never client data
     * @param retryable true if another attempt may succeed
     */
    public SignalHandlingException(String message, boolean retryable) {
        super(message, ErrorCode.INTERNAL_ERROR, retryable);
    }
}