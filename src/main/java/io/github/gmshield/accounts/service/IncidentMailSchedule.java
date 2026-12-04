package io.github.gmshield.accounts.service;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs one round of the incident notices' mails (Story 10.3) every {@code gmshield.accounts.incident-mail-every} (1 min).
 * A round makes up to 20 SMTP calls, so it runs on a thread of its own (a virtual thread), never on the scheduler's
 * single thread, which the other sweeps share; a tick while the previous round still runs is skipped. Switched off by
 * {@code gmshield.accounts.incident-mail.enabled=false} (the unit tests, which call the round).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "gmshield.accounts.incident-mail.enabled", havingValue = "true", matchIfMissing = true)
class IncidentMailSchedule implements DisposableBean {

    private final ObjectProvider<IncidentNotices> notices;
    private final ExecutorService rounds =
            Executors.newSingleThreadExecutor(Thread.ofVirtual().name("incident-mail").factory());
    private final AtomicBoolean running = new AtomicBoolean();

    IncidentMailSchedule(ObjectProvider<IncidentNotices> notices) {
        this.notices = notices;
    }

    @Scheduled(fixedDelayString = "${gmshield.accounts.incident-mail-every}")
    void run() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            rounds.execute(() -> {
                try {
                    notices.getObject().sendRound();
                } finally {
                    running.set(false);
                }
            });
        } catch (RejectedExecutionException shuttingDown) {
            running.set(false);
        }
    }

    @Override
    public void destroy() {
        rounds.shutdownNow();
    }
}
