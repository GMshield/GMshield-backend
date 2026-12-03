package io.github.gmshield.limits.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The memory of the whole server (Story 9.5): {@code /proc/meminfo} is the host's, inside a container too. */
@Component
class ServerMemory {

    private static final int KIB = 1024;

    private final Path source;

    ServerMemory(@Value("${gmshield.limits.meminfo:/proc/meminfo}") Path source) {
        this.source = source;
    }

    /** Its size and what is used (its size less what is available), in bytes. */
    record Space(long total, long used) {
    }

    Space space() {
        try {
            List<String> lines = Files.readAllLines(source, StandardCharsets.US_ASCII);
            long total = bytes(lines, "MemTotal:");
            return new Space(total, total - bytes(lines, "MemAvailable:"));
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    /** The bytes of a line such as {@code MemTotal:       16384 kB}. */
    private static long bytes(List<String> lines, String name) {
        String line = lines.stream().filter(text -> text.startsWith(name)).findFirst()
                .orElseThrow(() -> new IllegalStateException("meminfo.line_missing"));
        String[] words = line.substring(name.length()).strip().split(" ");
        return Math.multiplyExact(Long.parseLong(words[0]), KIB);
    }
}
