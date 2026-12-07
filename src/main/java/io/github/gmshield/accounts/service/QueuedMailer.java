package io.github.gmshield.accounts.service;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The mails of accounts, sent after the answer: {@link #send} queues the mail and returns at once, and one background
 * sender (a single virtual thread) hands the mails to the {@link MailTransport} in the order queued. A mail that cannot
 * be sent is logged as {@code mail.failed} by its kind and failure class only (never the address or the text) and the
 * next one goes on. The queue holds at most {@link #CAPACITY} mails waiting (behind the {@link GuardedMailer} of Story 8.5,
 * which holds most mails back at the day total; notices may still pass it, and a mail it counted may still be dropped
 * here): one
 * more is refused and logged as {@code mail.dropped} with its kind, and {@link #send} still returns. On shutdown the
 * queue gets {@link #DRAIN} to empty; what is left, the mail being sent included, is logged as a count
 * ({@code mail.dropped}). The queue is in memory: a mail lost to a crash, a shutdown or a full queue can be asked for
 * again when a request makes it ("Enviar de novo", which also resends "account exists", or a new recovery or
 * email-change request), but a notice of a change already made (password changed, email changed, Google linked) is
 * not sent again. In test mode the queue runs inline ({@link #inline}), so
 * the outbox holds the mail when the answer arrives.
 */
final class QueuedMailer implements Mailer {

    static final Duration DRAIN = Duration.ofSeconds(20);
    static final int CAPACITY = 500;
    private static final Logger log = LoggerFactory.getLogger(QueuedMailer.class);

    private final MailTransport transport;
    private final ExecutorService sender;
    private final Duration drain;
    /** The mails the sender holds right now (0 or 1), counted as dropped when shutdown cuts it off. */
    private final AtomicInteger sending = new AtomicInteger();
    private CompletableFuture<Void> queued = CompletableFuture.completedFuture(null);

    private QueuedMailer(MailTransport transport, ExecutorService sender, Duration drain) {
        this.transport = transport;
        this.sender = sender;
        this.drain = drain;
    }

    /** Sends in the background, one mail at a time, in order. */
    static QueuedMailer background(MailTransport transport) {
        return background(transport, DRAIN);
    }

    /** As {@link #background(MailTransport)}, with another time to drain on shutdown (tests). */
    static QueuedMailer background(MailTransport transport, Duration drain) {
        return background(transport, drain, CAPACITY);
    }

    /** As {@link #background(MailTransport)}, with another drain time and capacity (tests). */
    static QueuedMailer background(MailTransport transport, Duration drain, int capacity) {
        return new QueuedMailer(transport, new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(capacity), Thread.ofVirtual().name("mail-sender-", 0).factory()), drain);
    }

    /** Sends in the caller's thread before {@link #send} returns (test mode), with the same logging. */
    static QueuedMailer inline(MailTransport transport) {
        return new QueuedMailer(transport, null, Duration.ZERO);
    }

    @Override
    public void send(OutgoingMail mail) {
        if (sender == null) {
            deliver(mail);
            return;
        }
        try {
            synchronized (this) {
                queued = CompletableFuture.runAsync(() -> deliver(mail), sender);
            }
        } catch (RejectedExecutionException stopping) {
            log.atWarn().addKeyValue("kind", mail.kind()).addKeyValue("count", 1).log("mail.dropped");
        }
    }

    /** Completes once every mail queued so far has been handed over or has failed (tests). */
    synchronized CompletableFuture<Void> settled() {
        return queued;
    }

    private void deliver(OutgoingMail mail) {
        sending.incrementAndGet();
        try {
            transport.deliver(mail);
        } catch (RuntimeException failed) {
            log.atWarn().addKeyValue("kind", mail.kind()).addKeyValue("failure", failed.getClass().getSimpleName())
                    .log("mail.failed");
        } finally {
            sending.decrementAndGet();
        }
    }

    @PreDestroy
    void stop() {
        if (sender == null) {
            return;
        }
        sender.shutdown();
        try {
            if (sender.awaitTermination(drain.toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        // Read before the interrupt, which may let the mail being sent end before it is counted.
        int cutOff = sending.get();
        List<Runnable> left = sender.shutdownNow();
        log.atWarn().addKeyValue("count", left.size() + cutOff).log("mail.dropped");
    }
}
