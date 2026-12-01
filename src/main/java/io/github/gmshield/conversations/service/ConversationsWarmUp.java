package io.github.gmshield.conversations.service;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Warms the current conversation's route once at start, before the web server opens its port: their JPA queries are prepared on
 * first use, and the first page after a start used to ask for them all at once and wait 3 to 4 s, past the
 * frontend's 2 s limit (seen 2026-12-01; after the warm-ups, 0.2 to 0.35 s). The reads run for a random owner that holds nothing, so nothing is found and
 * nothing is written. Logs {@code warm_up.done} with the milliseconds, or {@code warm_up.failed} with the failure's
 * class; never throws, so it never fails the start (it delays it by its own time). Switched off by
 * {@code gmshield.conversations.warm-up.enabled=false} ({@code application-unit.yaml}: the unit tests have no database).
 */
@Component
@ConditionalOnProperty(name = "gmshield.conversations.warm-up.enabled", havingValue = "true", matchIfMissing = true)
class ConversationsWarmUp implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(ConversationsWarmUp.class);

    private final Conversations conversations;

    ConversationsWarmUp(Conversations conversations) {
        this.conversations = conversations;
    }

    @Override
    public void afterSingletonsInstantiated() {
        long started = System.nanoTime();
        try {
            OwnerContext.runAs(UUID.randomUUID(), () -> {
                try {
                    conversations.current();
                } catch (ApiException expected) {
                    // No campaign for an owner that holds nothing: request.not_found, as for the route. It stops at
                    // the campaign, so the scope reads behind it are prepared by the first real request.
                    if (expected.problem().status() != 404) {
                        throw expected;
                    }
                }
            });
            log.atInfo().addKeyValue("module", "conversations")
                    .addKeyValue("ms", (System.nanoTime() - started) / 1_000_000).log("warm_up.done");
        } catch (RuntimeException failed) {
            log.atWarn().addKeyValue("module", "conversations").addKeyValue("failure", failed.getClass().getSimpleName())
                    .log("warm_up.failed");
        }
    }
}
