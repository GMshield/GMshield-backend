package io.github.gmshield.shared.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** F17 part A: the production secrets read from files, against the spec's I/O matrix. */
class SecretFilesTest {

    private static final String PASSWORD = "GMSHIELD_DB_PASSWORD";
    private static final String MASTER = "GMSHIELD_VAULT_MASTER_KEY";
    private static final String VALUE = "s3cr3t-value-never-printed";

    @TempDir
    private Path folder;

    @Test
    void withoutTheFolderNothingIsReadAndNothingIsRefused() {
        SecretFiles.Read read = SecretFiles.read(folder.resolve("absent"), StartupSettings.SECRETS, Map.of());

        assertThat(read.refused()).isFalse();
        assertThat(read.values()).isEmpty();
        assertThat(read.merged(Map.of(PASSWORD, VALUE))).containsExactly(Map.entry(PASSWORD, VALUE));
    }

    @Test
    void eachListedFileGivesItsValueAndTheEnvironmentKeepsTheRest() throws Exception {
        write(PASSWORD, VALUE);
        write(MASTER, "key\n");

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of("GMSHIELD_DB_USER", "gmshield"));

        assertThat(read.refused()).isFalse();
        assertThat(read.values()).containsOnly(Map.entry(PASSWORD, VALUE), Map.entry(MASTER, "key"));
        assertThat(read.merged(Map.of("GMSHIELD_DB_USER", "gmshield"))).containsOnly(Map.entry(PASSWORD, VALUE),
                Map.entry(MASTER, "key"), Map.entry("GMSHIELD_DB_USER", "gmshield"));
    }

    @Test
    void oneTrailingLineEndIsRemovedAndNothingElse() throws Exception {
        String[][] cases = {{"key\n", "key"}, {"key\r\n", "key"}, {"key", "key"}, {"key\n\n", "key\n"},
            {" key \n", " key "}, {"key\r", "key\r"}, {"a\nb\n", "a\nb"}};
        for (String[] each : cases) {
            write(PASSWORD, each[0]);

            assertThat(SecretFiles.read(folder, List.of(PASSWORD), Map.of()).values().get(PASSWORD)).as(each[0])
                    .isEqualTo(each[1]);
        }
    }

    @Test
    void aNameInTheEnvironmentAndInAFileIsRefusedNamingItWithoutItsValue() throws Exception {
        write(PASSWORD, VALUE);
        write(MASTER, VALUE);

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of(MASTER, "other"));

        assertThat(read.refusalReason()).isEqualTo(SecretFiles.REASON_ENVIRONMENT_AND_FILE);
        assertThat(read.refusedSettings()).containsExactly(MASTER);
        assertThat(read.values()).isEmpty();
        assertThat(read.toString()).doesNotContain(VALUE).doesNotContain("other");
    }

    @Test
    void aBlankVariableBesideAFileIsNoConflictAndTheFileWins() throws Exception {
        write(PASSWORD, VALUE);

        SecretFiles.Read read = SecretFiles.read(folder, List.of(PASSWORD), Map.of(PASSWORD, "  "));

        assertThat(read.refused()).isFalse();
        assertThat(read.merged(Map.of(PASSWORD, "  "))).containsEntry(PASSWORD, VALUE);
    }

    @Test
    void anEmptyFileCountsAsUnsetAndIsNoConflict() throws Exception {
        write(PASSWORD, "");
        write(MASTER, "\n");

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of(PASSWORD, VALUE));

        assertThat(read.refused()).isFalse();
        assertThat(read.values()).isEmpty();
    }

    @Test
    void aBlankFileCountsAsUnsetAndIsNoConflictBesideASetVariable() throws Exception {
        write(PASSWORD, " \t \n");

        SecretFiles.Read read = SecretFiles.read(folder, List.of(PASSWORD), Map.of(PASSWORD, VALUE));

        assertThat(read.refused()).isFalse();
        assertThat(read.values()).isEmpty();
    }

    @Test
    void aDirectoryUnderAListedNameIsRefused() throws Exception {
        Files.createDirectory(folder.resolve(PASSWORD));

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of());

        assertThat(read.refusalReason()).isEqualTo(SecretFiles.REASON_FILE_UNUSABLE);
        assertThat(read.refusedSettings()).containsExactly(PASSWORD);
    }

    @Test
    void aFileThatCannotBeReadIsRefused() throws Exception {
        Path file = write(PASSWORD, VALUE);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(file), "root reads a file of mode 000");

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of());

        assertThat(read.refusalReason()).isEqualTo(SecretFiles.REASON_FILE_UNUSABLE);
        assertThat(read.refusedSettings()).containsExactly(PASSWORD);
    }

    @Test
    void aLinkToNothingUnderAListedNameIsRefusedAndALinkToAFileIsRead() throws Exception {
        Path target = Files.writeString(folder.resolve("elsewhere"), VALUE + "\n");
        Files.createSymbolicLink(folder.resolve(PASSWORD), target);
        Files.createSymbolicLink(folder.resolve(MASTER), folder.resolve("nothing"));

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of());

        assertThat(read.refusalReason()).isEqualTo(SecretFiles.REASON_FILE_UNUSABLE);
        assertThat(read.refusedSettings()).containsExactly(MASTER);
        assertThat(SecretFiles.read(folder, List.of(PASSWORD), Map.of()).values()).containsEntry(PASSWORD, VALUE);
    }

    @Test
    void aFileOver64KibIsRefusedAndOneOfExactly64KibIsRead() throws Exception {
        write(PASSWORD, "a".repeat(SecretFiles.MAX_BYTES));
        write(MASTER, "a".repeat(SecretFiles.MAX_BYTES + 1));

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of());

        assertThat(read.refusalReason()).isEqualTo(SecretFiles.REASON_FILE_UNUSABLE);
        assertThat(read.refusedSettings()).containsExactly(MASTER);
        assertThat(SecretFiles.read(folder, List.of(PASSWORD), Map.of()).values().get(PASSWORD))
                .hasSize(SecretFiles.MAX_BYTES);
    }

    @Test
    void aFileThatIsNotUtf8IsRefused() throws Exception {
        Files.write(folder.resolve(PASSWORD), new byte[] {'k', (byte) 0xff, 'y'});

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of());

        assertThat(read.refusedSettings()).containsExactly(PASSWORD);
    }

    @Test
    void aFileOfAnotherNameIsIgnored() throws Exception {
        write("OTHER", VALUE);
        write("GMSHIELD_DB_URL", "jdbc:postgresql://elsewhere/gmshield");
        Files.createDirectory(folder.resolve("GMSHIELD_PUBLIC_URL"));

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of());

        assertThat(read.refused()).isFalse();
        assertThat(read.values()).isEmpty();
    }

    @Test
    void theValuesNeverAppearInTheReadsText() throws Exception {
        write(PASSWORD, VALUE);

        SecretFiles.Read read = SecretFiles.read(folder, StartupSettings.SECRETS, Map.of());

        assertThat(read.toString()).contains(PASSWORD).doesNotContain(VALUE);
    }

    private Path write(String name, String content) throws Exception {
        return Files.writeString(folder.resolve(name), content, StandardCharsets.UTF_8);
    }
}
