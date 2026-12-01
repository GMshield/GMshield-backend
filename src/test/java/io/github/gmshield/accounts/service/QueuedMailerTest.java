package io.github.gmshield.accounts.service;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.MailSendException;

/**
 * The mail queue: the answer never waits for the transport, one sender sends in order, a failure is logged by kind and
 * class and does not stop the next mail, and shutdown drains what it can and counts what it drops.
 */
class QueuedMailerTest {

    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(QueuedMailer.class);

    @BeforeEach
    void capture() {
        logged.list = new CopyOnWriteArrayList<>();
        logged.start();
        logger.addAppender(logged);
    }

    @AfterEach
    void release() {
        logger.detachAppender(logged);
    }

    @Test
    void sendReturnsAtOnceAndOneSenderSendsInOrderPastAFailure() throws Exception {
        CountDownLatch gmail = new CountDownLatch(1);
        List<String> sent = new CopyOnWriteArrayList<>();
        List<String> threads = new CopyOnWriteArrayList<>();
        QueuedMailer mailer = QueuedMailer.background(mail -> {
            awaitQuietly(gmail);
            threads.add(Thread.currentThread().getName());
            if (mail.to().startsWith("refused")) {
                throw new MailSendException("550 " + mail.to() + " " + mail.text());
            }
            sent.add(mail.to());
        });
        try {
            long started = System.nanoTime();
            mailer.send(mail("one@example.test"));
            mailer.send(mail("refused@example.test"));
            mailer.send(mail("three@example.test"));
            // Matrix row "Sign-up, Gmail slow": Gmail has not answered, the caller already has.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
            assertThat(sent).isEmpty();

            gmail.countDown();
            mailer.settled().get(5, TimeUnit.SECONDS);

            // Matrix row "Several mails at once": all sent, in order, by one sender.
            assertThat(sent).containsExactly("one@example.test", "three@example.test");
            assertThat(threads).hasSize(3).allMatch(name -> name.equals(threads.getFirst()))
                    .allMatch(name -> name.startsWith("mail-sender-"));
        } finally {
            mailer.stop();
        }
        String lines = lines();
        assertThat(lines).contains("mail.failed").contains("\"kind\":\"confirmation\"")
                .contains("\"failure\":\"MailSendException\"").doesNotContain("refused@example.test")
                .doesNotContain("segredo");
        assertThat(lines).doesNotContain("mail.dropped");
    }

    @Test
    void shutdownDrainsTheQueueWithinItsTime() {
        List<String> sent = new CopyOnWriteArrayList<>();
        QueuedMailer mailer = QueuedMailer.background(mail -> {
            sleepQuietly(100);
            sent.add(mail.to());
        });
        mailer.send(mail("one@example.test"));
        mailer.send(mail("two@example.test"));

        mailer.stop();

        // Matrix row "Shutdown with queued mails": both sent within the drain time.
        assertThat(sent).containsExactly("one@example.test", "two@example.test");
        assertThat(lines()).doesNotContain("mail.dropped");
    }

    @Test
    void whatShutdownCannotDrainIsLoggedAsACountWithTheMailBeingSent() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch never = new CountDownLatch(1);
        QueuedMailer mailer = QueuedMailer.background(mail -> {
            started.countDown();
            awaitQuietly(never);
        }, Duration.ofMillis(200));
        mailer.send(mail("one@example.test"));
        mailer.send(mail("two@example.test"));
        mailer.send(mail("three@example.test"));
        // The first mail is in the sender's hands before shutdown starts.
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        mailer.stop();
        // A mail queued after shutdown is dropped too, and counted.
        mailer.send(mail("late@example.test"));

        List<ILoggingEvent> dropped = dropped();
        assertThat(dropped).hasSize(2);
        // The one being sent and the two behind it.
        assertThat(dropped.getFirst().getKeyValuePairs()).anySatisfy(pair -> {
            assertThat(pair.key).isEqualTo("count");
            assertThat(pair.value).isEqualTo(3);
        });
        assertThat(lines()).doesNotContain("@example.test");
    }

    @Test
    void aFullQueueRefusesTheNextMailWithItsKindAndSendStillReturns() throws Exception {
        assertThat(QueuedMailer.CAPACITY).isEqualTo(500);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch gmail = new CountDownLatch(1);
        List<String> sent = new CopyOnWriteArrayList<>();
        QueuedMailer mailer = QueuedMailer.background(mail -> {
            started.countDown();
            awaitQuietly(gmail);
            sent.add(mail.to());
        }, Duration.ofSeconds(5), 2);
        try {
            mailer.send(mail("one@example.test"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            mailer.send(mail("two@example.test"));
            mailer.send(mail("three@example.test"));

            mailer.send(new OutgoingMail(OutgoingMail.RECOVERY, "four@example.test", "s", "t", "h"));

            List<ILoggingEvent> dropped = dropped();
            assertThat(dropped).hasSize(1);
            assertThat(dropped.getFirst().getKeyValuePairs()).anySatisfy(pair -> {
                assertThat(pair.key).isEqualTo("kind");
                assertThat(pair.value).isEqualTo("recovery");
            });
            gmail.countDown();
            mailer.settled().get(5, TimeUnit.SECONDS);
            assertThat(sent).containsExactly("one@example.test", "two@example.test", "three@example.test");
        } finally {
            gmail.countDown();
            mailer.stop();
        }
        assertThat(lines()).doesNotContain("four@example.test");
    }

    /** A Spring context that holds the background mailer as a bean, as {@link MailConfiguration} does. */
    @Configuration
    static class SlowMailerContext {
        static final List<String> SENT = new CopyOnWriteArrayList<>();

        @Bean
        Mailer mailer() {
            return QueuedMailer.background(mail -> {
                sleepQuietly(200);
                SENT.add(mail.to());
            });
        }
    }

    @Test
    void closingTheSpringContextDrainsTheQueue() {
        SlowMailerContext.SENT.clear();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(SlowMailerContext.class)) {
            Mailer mailer = context.getBean(Mailer.class);
            mailer.send(mail("one@example.test"));
            mailer.send(mail("two@example.test"));
        }
        // Spring ran the bean's @PreDestroy stop(), which waited for both.
        assertThat(SlowMailerContext.SENT).containsExactly("one@example.test", "two@example.test");
        assertThat(lines()).doesNotContain("mail.dropped");
    }

    private List<ILoggingEvent> dropped() {
        return logged.list.stream().filter(event -> "mail.dropped".equals(event.getFormattedMessage())).toList();
    }

    @Test
    void inlineSendsBeforeSendReturnsAndNeverThrows() {
        List<String> sent = new CopyOnWriteArrayList<>();
        QueuedMailer mailer = QueuedMailer.inline(mail -> {
            if (mail.to().startsWith("refused")) {
                throw new IllegalStateException(mail.to());
            }
            sent.add(mail.to());
        });

        mailer.send(mail("one@example.test"));
        assertThat(sent).containsExactly("one@example.test");
        mailer.send(mail("refused@example.test"));
        mailer.stop();

        assertThat(lines()).contains("mail.failed").contains("\"failure\":\"IllegalStateException\"")
                .doesNotContain("refused@example.test");
    }

    private static OutgoingMail mail(String to) {
        return new OutgoingMail(OutgoingMail.CONFIRMATION, to, "Assunto", "/confirm?token=segredo", "<p>segredo</p>");
    }

    private String lines() {
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        return String.join("", logged.list.stream().map(formatter::format).toList());
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
