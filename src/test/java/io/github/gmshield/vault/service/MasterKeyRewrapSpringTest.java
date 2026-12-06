package io.github.gmshield.vault.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.gmshield.GmshieldApplication;
import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.shared.service.JsonLineLogFormatter;
import io.github.gmshield.vault.data.DataKeyStore;
import io.github.gmshield.vault.data.InMemoryDataKeyStore;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * F6 part A as the application wires it: the previous master key from the settings, the pass at start that wraps every
 * data key under it again under the master key, its one line, and a bad previous key that stops the start by name.
 */
class MasterKeyRewrapSpringTest {

    /** application-unit.yaml's keys (32 bytes of 1 and of 2) and a previous key of 32 bytes of 3. */
    private static final byte[] MASTER = filled(1);
    private static final byte[] INDEX = filled(2);
    private static final String PREVIOUS = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=";
    private static final UUID[] OWNERS = {Ids.newId(), Ids.newId()};

    /**
     * The data keys the start finds: two owners' keys wrapped under the previous key. Not a {@code @Configuration}, so
     * the application's scan never picks it up; it is a source of this test's contexts only.
     */
    static class StoredUnderPrevious {
        @Bean
        @Primary
        DataKeyStore storedUnderPrevious() {
            InMemoryDataKeyStore store = new InMemoryDataKeyStore();
            DataKeys previous = new DataKeys(store, new VaultKeys(filled(3), INDEX));
            for (UUID owner : OWNERS) {
                previous.current(owner);
            }
            return store;
        }
    }

    @Test
    void theStartRewrapsUnderTheMasterKeyAndAPassLogsCountsOnly() {
        InMemoryDataKeyStore store;
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.list = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(GmshieldApplication.class,
                StoredUnderPrevious.class).profiles("unit")
                .run("--server.port=0", "--gmshield.vault.previous-master-key=" + PREVIOUS,
                        "--gmshield.vault.master-rewrap.enabled=true")) {
            store = (InMemoryDataKeyStore) context.getBean(DataKeyStore.class);
            // Spring's logging is set up during the start, which drops an appender added before it: the start's own line
            // is not seen here, so a second pass (the next start's) is, and finds every key already re-wrapped.
            appender.start();
            Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            root.addAppender(appender);
            try {
                assertThat(context.getBean(MasterKeyRewrap.class).run())
                        .isEqualTo(new DataKeys.RewrapCounts(0, OWNERS.length, 0, 0, 0));
            } finally {
                root.detachAppender(appender);
                appender.stop();
            }
        }

        DataKeys masterAlone = new DataKeys(store, new VaultKeys(MASTER, INDEX));
        DataKeys previousAlone = new DataKeys(store, new VaultKeys(filled(3), INDEX));
        for (UUID owner : OWNERS) {
            assertThat(masterAlone.byVersion(owner, 1)).isNotNull();
            assertThatThrownBy(() -> previousAlone.byVersion(owner, 1)).isInstanceOf(IntegrityException.class);
        }
        JsonLineLogFormatter formatter = new JsonLineLogFormatter();
        List<String> lines = appender.list.stream().map(formatter::format).toList();
        JsonNode line = lines.stream().map(JsonMapper.builder().build()::readTree)
                .filter(json -> json.path("event").asString().equals("vault.master_rewrapped")).findFirst().orElseThrow();
        assertThat(line.path("current").asInt()).isEqualTo(OWNERS.length);
        assertThat(line.path("previousKey").asBoolean()).isTrue();
        assertThat(line.path("write").asBoolean()).isTrue();
        assertThat(String.join("\n", lines)).doesNotContain(PREVIOUS, Base64.getEncoder().encodeToString(MASTER),
                Base64.getEncoder().encodeToString(INDEX));
    }

    @Test
    void aPreviousKeyEqualToTheMasterKeyStopsTheStartWithoutShowingIt() {
        String master = Base64.getEncoder().encodeToString(MASTER);
        assertThatThrownBy(() -> new SpringApplicationBuilder(GmshieldApplication.class)
                        .profiles("unit")
                        .run("--server.port=0", "--gmshield.vault.previous-master-key=" + master)
                        .close())
                .hasStackTraceContaining("setting.invalid")
                .hasStackTraceContaining("GMSHIELD_VAULT_PREVIOUS_MASTER_KEY")
                .satisfies(e -> {
                    java.io.StringWriter out = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(out));
                    assertThat(out.toString()).doesNotContain(master);
                });
    }

    private static byte[] filled(int value) {
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) value);
        return key;
    }
}
