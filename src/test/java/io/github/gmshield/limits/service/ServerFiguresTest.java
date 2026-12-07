package io.github.gmshield.limits.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The server's disk and memory (Story 9.5): what is read, and that one that cannot be read hides only itself. */
class ServerFiguresTest {

    @TempDir
    private Path folder;

    @Test
    void theDiskHasTheSamePercentAsTheRuleOfAFullDisk() {
        ServerDisk disk = new ServerDisk(folder);

        ServerFigures.Disk read = new ServerFigures(disk, memory("")).disk().orElseThrow();

        assertThat(read.totalBytes()).isPositive();
        assertThat(read.usedBytes()).isBetween(0L, read.totalBytes());
        assertThat(read.usedPercent()).isBetween(disk.usedPercent() - 1, disk.usedPercent() + 1);
    }

    @Test
    void theMemoryIsTheTotalAndWhatIsNotAvailable() {
        ServerFigures figures = new ServerFigures(new ServerDisk(folder), memory("""
                MemTotal:       16384 kB
                MemFree:         1024 kB
                MemAvailable:    4096 kB
                """));

        assertThat(figures.memory()).hasValue(new ServerFigures.Memory(16384L * 1024, 12288L * 1024));
    }

    @Test
    void memoryThatCannotBeReadIsEmptyAndTheDiskIsStillRead() {
        for (String text : new String[] {"", "MemTotal: 16384 kB\n", "MemTotal: many kB\nMemAvailable: 1 kB\n",
            "MemTotal:\nMemAvailable: 1 kB\n"}) {
            ServerFigures figures = new ServerFigures(new ServerDisk(folder), memory(text));
            assertThat(figures.memory()).as(text).isEmpty();
            assertThat(figures.disk()).isPresent();
        }
        assertThat(new ServerFigures(new ServerDisk(folder), new ServerMemory(folder.resolve("none"))).memory()).isEmpty();
    }

    @Test
    void aDiskThatCannotBeReadIsEmptyAndTheMemoryIsStillRead() {
        ServerDisk unreadable = new ServerDisk(folder) {
            @Override
            Space space() {
                throw new UncheckedIOException(new IOException("gone"));
            }
        };
        ServerFigures figures = new ServerFigures(unreadable, memory("MemTotal: 8 kB\nMemAvailable: 2 kB\n"));

        assertThat(figures.disk()).isEmpty();
        assertThat(figures.memory()).hasValue(new ServerFigures.Memory(8192, 6144));
    }

    private ServerMemory memory(String text) {
        try {
            return new ServerMemory(Files.writeString(folder.resolve("meminfo"), text));
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }
}
