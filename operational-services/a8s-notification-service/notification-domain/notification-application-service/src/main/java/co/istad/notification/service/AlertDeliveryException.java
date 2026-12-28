package co.istad.notification.service;

import co.istad.a8scommoncore.exception.DomainException;

/** An alert did not go out. The message is shown to the user, so it never holds a token or password. */
public class AlertDeliveryException extends DomainException {

    private final boolean retryable;

    public AlertDeliveryException(String message, boolean retryable) {
        super(message);
        this.retryable = retryable;
    }

    /** True for a passing problem such as a timeout; false when the user must change something. */
    public boolean isRetryable() {
        return retryable;
    }
}
