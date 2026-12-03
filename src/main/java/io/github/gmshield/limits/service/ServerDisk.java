package io.github.gmshield.limits.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The disk that holds the file store ({@code gmshield.files.dir}), or its nearest folder that exists (Story 9.3). */
@Component
class ServerDisk {

    private final Path directory;

    ServerDisk(@Value("${gmshield.files.dir}") Path directory) {
        this.directory = directory.toAbsolutePath();
    }

    /** Its size and what is used, in bytes, and {@link #usedPercent} (Story 9.5). */
    record Space(long total, long used, int usedPercent) {
    }

    /** Its use in percent, as {@code df} counts it: what is used, of that and what is left to use; rounded down. */
    int usedPercent() {
        return space().usedPercent();
    }

    Space space() {
        Path existing = directory;
        while (!Files.exists(existing) && existing.getParent() != null) {
            existing = existing.getParent();
        }
        try {
            FileStore disk = Files.getFileStore(existing);
            long total = disk.getTotalSpace();
            long unallocated = disk.getUnallocatedSpace();
            return new Space(total, total - unallocated, percent(total, unallocated, disk.getUsableSpace()));
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    static int percent(long total, long unallocated, long usable) {
        long used = total - unallocated;
        double whole = (double) used + usable;
        return whole <= 0 ? 100 : (int) (used * 100.0 / whole);
    }
}
