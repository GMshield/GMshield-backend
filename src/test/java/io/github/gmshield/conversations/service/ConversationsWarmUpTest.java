package io.github.gmshield.conversations.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** The warm-up at start never stops the start: a failing read is logged by its class, as {@code warm_up.failed}. */
class ConversationsWarmUpTest {

    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger log = (Logger) LoggerFactory.getLogger(ConversationsWarmUp.class);

    @BeforeEach
    void captureLog() {
        logged.list = new CopyOnWriteArrayList<>();
        logged.start();
        log.addAppender(logged);
    }

    @AfterEach
    void releaseLog() {
        log.detachAppender(logged);
    }

    @Test
    void aReadThatFailsIsLoggedByItsClassAndNeverThrows() {
        Conversations failing = mock(Conversations.class, withSettings().defaultAnswer(invocation -> {
            throw new IllegalStateException("database away");
        }));

        assertThatCode(() -> new ConversationsWarmUp(failing).afterSingletonsInstantiated()).doesNotThrowAnyException();

        assertThat(logged.list).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("warm_up.failed");
            assertThat(event.getKeyValuePairs()).anySatisfy(pair -> {
                assertThat(pair.key).isEqualTo("failure");
                assertThat(pair.value).isEqualTo("IllegalStateException");
            });
        });
    }
}
