package io.github.gmshield.shared.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Production secrets given as files (security report F17 part A), beside the environment.
 *
 * <ul>
 *   <li>Folder {@link #SECRETS_DIR}, beside the certificates' {@link StartupSettings#CERTS_DIR}; each file is named after
 *       its setting. Only the names asked for (the backend's {@link StartupSettings#SECRETS}) are read: any other file in
 *       the folder is ignored. Without the folder nothing changes.</li>
 *   <li>The value is the file's whole content in UTF-8 with one trailing line end ({@code \n} or {@code \r\n}) removed.
 *       Beyond that it is checked and used exactly as the same value from the environment. An empty or blank file counts
 *       as an unset setting.</li>
 *   <li>Refused, naming the setting and never a value or a file's content: a name both in the environment (not blank)
 *       and in a file ({@link #REASON_ENVIRONMENT_AND_FILE}); a listed file that cannot be read, is not a regular file,
 *       is larger than {@link #MAX_BYTES} or is not UTF-8, a link to nothing included ({@link #REASON_FILE_UNUSABLE}).</li>
 * </ul>
 *
 * The values reach Spring as its first property source ({@code GmshieldApplication}), never {@code System.getenv}.
 * That source, {@code gmshieldSecretFiles}, wins over command-line arguments and system properties too: the conflict
 * check sees only the environment. The values are never logged; they stay out of every log only while nothing dumps
 * Spring's environment (today only {@code /actuator/health} answers).
 *
 * <p>Not Spring's {@code configtree:} import: it has no refusal of a name given twice, no size limit and no UTF-8
 * check, and it is read after the start-up check ({@link StartupSettings}), which must see the files' values.
 */
public final class SecretFiles {

    /** Where the pipeline will mount the service's secrets (read-only, F17 part B). Fixed: no setting moves it. */
    public static final String SECRETS_DIR = "/run/gmshield/secrets";
    /** The largest secret file read: 64 KiB. */
    public static final int MAX_BYTES = 64 * 1024;
    public static final String REASON_ENVIRONMENT_AND_FILE = "setting.environment_and_file";
    public static final String REASON_FILE_UNUSABLE = "setting.file_unusable";

    private SecretFiles() {
    }

    /**
     * What the files gave: the values of the listed names whose file is there and not empty, or a refusal. Holds
     * values: never printed (the record's own {@code toString} is replaced).
     */
    public record Read(Map<String, String> values, String refusalReason, List<String> refusedSettings) {

        public Read {
            values = Map.copyOf(values);
            refusedSettings = List.copyOf(refusedSettings);
        }

        public boolean refused() {
            return refusalReason != null;
        }

        /** The environment with the files' values added (a file's value replaces a blank variable of the same name). */
        public Map<String, String> merged(Map<String, String> environment) {
            Map<String, String> merged = new HashMap<>(environment);
            merged.putAll(values);
            return merged;
        }

        @Override
        public String toString() {
            return "SecretFiles.Read[names=" + values.keySet().stream().sorted().toList() + ", refusalReason="
                    + refusalReason + ", refusedSettings=" + refusedSettings + "]";
        }
    }

    /** Reads the files of {@code names} in {@code folder}, against the environment the process started with. */
    public static Read read(Path folder, List<String> names, Map<String, String> environment) {
        Map<String, String> values = new LinkedHashMap<>();
        List<String> unusable = new ArrayList<>();
        List<String> twice = new ArrayList<>();
        for (String name : names) {
            Optional<String> value;
            try {
                value = readOne(folder.resolve(name));
            } catch (Unusable | IOException | SecurityException refused) {
                unusable.add(name);
                continue;
            }
            if (value.isEmpty() || value.get().isBlank()) {
                continue;                       // empty or blank: unset, as a blank variable is
            }
            String variable = environment.get(name);
            if (variable != null && !variable.isBlank()) {
                twice.add(name);
            } else {
                values.put(name, value.get());
            }
        }
        if (!unusable.isEmpty()) {
            return new Read(Map.of(), REASON_FILE_UNUSABLE, unusable);
        }
        if (!twice.isEmpty()) {
            return new Read(Map.of(), REASON_ENVIRONMENT_AND_FILE, twice);
        }
        return new Read(values, null, List.of());
    }

    /** The file's value, empty when there is no such file (or no folder). */
    private static Optional<String> readOne(Path file) throws IOException, Unusable {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (NoSuchFileException absent) {
            if (Files.isSymbolicLink(file)) {
                throw new Unusable();           // a link to nothing: there, but it cannot be read
            }
            return Optional.empty();
        }
        if (!attributes.isRegularFile() || attributes.size() > MAX_BYTES) {
            throw new Unusable();
        }
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(MAX_BYTES + 1);
        }
        try {
            if (bytes.length > MAX_BYTES) {
                throw new Unusable();
            }
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            return Optional.of(withoutOneLineEnd(text));
        } catch (CharacterCodingException notUtf8) {
            throw new Unusable();
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    /** The text without one trailing {@code \r\n} or {@code \n}; any other trailing character stays. */
    static String withoutOneLineEnd(String text) {
        if (text.endsWith("\r\n")) {
            return text.substring(0, text.length() - 2);
        }
        if (text.endsWith("\n")) {
            return text.substring(0, text.length() - 1);
        }
        return text;
    }

    /** A listed file that is there but cannot be used. Carries no message: neither a path nor a value. */
    private static final class Unusable extends Exception {
        private static final long serialVersionUID = 1L;

        Unusable() {
            super(null, null, false, false);
        }
    }
}
