package io.github.gmshield.accounts.service;

/**
 * Sends the mails of accounts. Outside test mode Gmail's SMTP ({@link SmtpMailer}); in test mode the in-memory
 * outbox ({@link MailStandIn}). Only the backend sends mail.
 */
public interface Mailer {

    /** Sends one mail, or throws {@code server.unavailable} (503) when it cannot; the failure never names the address. */
    void send(OutgoingMail mail);
}
