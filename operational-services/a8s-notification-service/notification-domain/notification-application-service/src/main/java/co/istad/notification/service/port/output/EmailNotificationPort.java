package co.istad.notification.service.port.output;

public interface EmailNotificationPort {

    /** Best effort: a failure is only logged. */
    void sendEmail(String toEmail, String subject, String contentHtml);

    /** Throws AlertDeliveryException when the mail server did not take the message. */
    void deliverEmail(String toEmail, String subject, String contentHtml);
}
