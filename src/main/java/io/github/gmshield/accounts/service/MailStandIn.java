package io.github.gmshield.accounts.service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Test mode's mail (Story 8.1, AD-28): no internet and no secret. Each mail, its plain text and its HTML, goes to an in-memory
 * outbox of the newest {@value #KEPT} mails, filled before the answer ({@link QueuedMailer#inline}) and read through {@code GET /api/v1/test-mode/mail/latest}, which exists only under the
 * test-mode profile.
 */
public final class MailStandIn implements MailTransport {

    static final int KEPT = 200;
    private static final Logger log = LoggerFactory.getLogger(MailStandIn.class);

    private final Deque<OutgoingMail> outbox = new ArrayDeque<>();

    @Override
    public synchronized void deliver(OutgoingMail mail) {
        outbox.addFirst(mail);
        while (outbox.size() > KEPT) {
            outbox.removeLast();
        }
        log.atInfo().addKeyValue("kind", mail.kind()).log("mail.sent");
    }

    /** The newest mail, to this address when one is given (compared without case). */
    public synchronized Optional<OutgoingMail> latest(String to) {
        return outbox.stream().filter(mail -> to == null || to.isBlank() || mail.to().equalsIgnoreCase(to.strip()))
                .findFirst();
    }
}
