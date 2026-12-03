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

    /** Its use in percent, as {@code df} counts it: what is used, of that and what is left to use; rounded down. */
    int usedPercent() {
        Path existing = directory;
        while (!Files.exists(existing) && existing.getParent() != null) {
            existing = existing.getParent();
        }
        try {
            FileStore disk = Files.getFileStore(existing);
            return percent(disk.getTotalSpace(), disk.getUnallocatedSpace(), disk.getUsableSpace());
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
