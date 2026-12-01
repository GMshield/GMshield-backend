package io.github.gmshield.accounts.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link Mailer} every flow gets (Story 8.5): a mail not reserved yet goes out only when the {@link Guard} lets it
 * ({@link Guard#mayMail}: the limit per address per hour, and the day total), then to the {@link QueuedMailer}. A mail a
 * flow reserved already ({@link OutgoingMail#asReserved()}, one that carries a link) goes straight to the queue, so it is
 * counted once. A mail the guard holds back is not sent and the caller's answer stays the same. Like every
 * {@link Mailer} it never throws: when the counters cannot be read, the mail is not sent and is logged as
 * {@code mail.failed} by its kind and failure class only.
 */
final class GuardedMailer implements Mailer {

    private static final Logger log = LoggerFactory.getLogger(GuardedMailer.class);

    private final Mailer delegate;
    private final Guard guard;

    GuardedMailer(Mailer delegate, Guard guard) {
        this.delegate = delegate;
        this.guard = guard;
    }

    @Override
    public void send(OutgoingMail mail) {
        if (mail.reserved()) {
            delegate.send(mail);
            return;
        }
        boolean may;
        try {
            may = guard.mayMail(mail.to(), mail.kind());
        } catch (RuntimeException failed) {
            log.atWarn().addKeyValue("kind", mail.kind()).addKeyValue("failure", failed.getClass().getSimpleName())
                    .log("mail.failed");
            return;
        }
        if (may) {
            delegate.send(mail);
        }
    }
}
