package io.github.gmshield.limits.service;

import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** The server's disk and memory, for administrators (Story 9.5). What cannot be read is empty, and logged. */
@Service
public class ServerFigures {

    private static final Logger log = LoggerFactory.getLogger(ServerFigures.class);

    private final ServerDisk serverDisk;
    private final ServerMemory serverMemory;

    ServerFigures(ServerDisk serverDisk, ServerMemory serverMemory) {
        this.serverDisk = serverDisk;
        this.serverMemory = serverMemory;
    }

    /** The disk of the file store, in bytes, with the percent the rule of a full disk uses. */
    public record Disk(long totalBytes, long usedBytes, int usedPercent) {
    }

    /** The memory of the whole server, in bytes. */
    public record Memory(long totalBytes, long usedBytes) {
    }

    public Optional<Disk> disk() {
        return read("disk", () -> {
            ServerDisk.Space space = serverDisk.space();
            return new Disk(space.total(), space.used(), space.usedPercent());
        });
    }

    public Optional<Memory> memory() {
        return read("memory", () -> {
            ServerMemory.Space space = serverMemory.space();
            return new Memory(space.total(), space.used());
        });
    }

    private static <T> Optional<T> read(String figure, Supplier<T> source) {
        try {
            return Optional.of(source.get());
        } catch (RuntimeException unreadable) {
            log.atWarn().addKeyValue("figure", figure).addKeyValue("errorType", unreadable.getClass().getName())
                    .log("server.figure_unreadable");
            return Optional.empty();
        }
    }
}
