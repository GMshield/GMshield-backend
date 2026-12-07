package io.github.gmshield.materials.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.materials.service.MaterialActions;
import io.github.gmshield.materials.service.MaterialBelongings;
import io.github.gmshield.materials.service.MaterialDeletions;
import io.github.gmshield.materials.service.Materials;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.OwnerContext;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Story 8.6 part A: a download the client cancels mid-stream (the write fails with an {@link IOException}, as Tomcat's
 * ClientAbortException) ends quietly: {@code material.original_aborted} at info, no {@code material.original_served},
 * nothing rethrown to the error handler (which would log an error and write a problem onto a committed answer).
 */
class MaterialOriginalAbortTest {

    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private final Logger log = (Logger) LoggerFactory.getLogger(MaterialController.class);

    @BeforeEach
    void listen() {
        logged.start();
        log.addAppender(logged);
    }

    @AfterEach
    void stop() {
        log.detachAppender(logged);
    }

    @Test
    void anAbortedStreamLogsAbortedAtInfoAndThrowsNothing() throws Exception {
        UUID owner = Ids.newId();
        UUID material = Ids.newId();
        Materials materials = mock(Materials.class);
        Materials.Original original = mock(Materials.Original.class);
        when(original.size()).thenReturn(10L);
        when(original.format()).thenReturn("pdf");
        when(original.mediaType()).thenReturn("application/pdf");
        when(original.fileName()).thenReturn("Livro.pdf");
        when(original.fileId()).thenReturn(Ids.newId());
        doThrow(new IOException("Connection reset by peer")).when(original).writeTo(any(OutputStream.class));
        when(materials.original(material)).thenReturn(Optional.of(original));
        MaterialController controller = new MaterialController(materials, mock(MaterialActions.class),
                mock(MaterialBelongings.class), mock(MaterialDeletions.class));

        assertThatCode(() -> OwnerContext.callAs(owner, () -> {
            controller.original(material.toString(), new MockHttpServletResponse());
            return null;
        })).doesNotThrowAnyException();

        assertThat(logged.list).extracting(ILoggingEvent::getMessage).containsExactly("material.original_aborted");
        assertThat(logged.list).allSatisfy(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getFormattedMessage()).doesNotContain("Livro");
        });
    }
}
