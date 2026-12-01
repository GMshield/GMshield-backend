package io.github.gmshield.accounts.service;

/**
 * Sends the mails of accounts: {@link QueuedMailer} around a {@link MailTransport} (outside test mode Gmail's SMTP,
 * {@link SmtpMailer}, in the background; in test mode the in-memory outbox, {@link MailStandIn}, inline). Only the
 * backend sends mail.
 */
public interface Mailer {

    /**
     * Queues one mail and returns: it never throws, so a request answers the same whether the mail is later sent or
     * not. A mail that cannot be sent is logged as {@code mail.failed} by its kind and failure class only.
     */
    void send(OutgoingMail mail);
}
