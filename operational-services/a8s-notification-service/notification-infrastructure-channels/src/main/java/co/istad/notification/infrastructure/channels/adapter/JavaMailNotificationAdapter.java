package co.istad.notification.infrastructure.channels.adapter;

import co.istad.notification.service.AlertDeliveryException;
import co.istad.notification.service.port.output.EmailNotificationPort;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Slf4j
@Component
@RequiredArgsConstructor
public class JavaMailNotificationAdapter implements EmailNotificationPort {

    private final JavaMailSender mailSender;

    @Value("${a8s.mail.enabled:true}")
    private boolean enabled = true;

    @Value("${a8s.mail.from:}")
    private String from = "";

    @Value("${spring.mail.username:}")
    private String username = "";

    @Override
    public void sendEmail(String toEmail, String subject, String contentHtml) {
        try {
            deliverEmail(toEmail, subject, contentHtml);
        } catch (AlertDeliveryException ignored) {
            // Already logged with its cause.
        }
    }

    @Override
    public void deliverEmail(String toEmail, String subject, String contentHtml) {
        if (!enabled) {
            log.info("Email to {} not sent: MAIL_ENABLED is false", toEmail);
            throw new AlertDeliveryException("Email is switched off on this A8S server.", false);
        }
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(sender(), "A8S Cloud");
            helper.setTo(toEmail);
            helper.setSubject(subject);
            helper.setText(contentHtml, true);
            mailSender.send(message);
            log.info("Email notification successfully sent to: {}", toEmail);
        } catch (MailAuthenticationException e) {
            log.error("The mail server refused the login of A8S", e);
            throw new AlertDeliveryException("The mail server refused the login of A8S. Check MAIL_USERNAME and MAIL_PASSWORD.", false);
        } catch (Exception e) {
            log.error("Failed to dispatch email to: {}", toEmail, e);
            throw new AlertDeliveryException("The mail server did not accept the email. Check the address and try again.", isConnectionProblem(e));
        }
    }

    private String sender() {
        if (!from.isBlank()) {
            return from.trim();
        }
        return username.isBlank() ? "noreply@a8s.internal" : username.trim();
    }

    private static boolean isConnectionProblem(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException) {
                return true;
            }
        }
        return false;
    }
}
