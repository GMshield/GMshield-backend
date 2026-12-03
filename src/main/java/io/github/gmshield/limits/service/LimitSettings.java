package io.github.gmshield.limits.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

/**
 * The values of the limits (Story 9.3), Spring properties that the environment overrides ({@code application.yaml},
 * {@code gmshield.limits}). They apply to ordinary accounts, but {@code server-disk-percent}: from that use of the
 * server's disk on, every new upload is refused. A start with a value out of range is refused, naming the settings only.
 */
@Component
public class LimitSettings {

    private final long fileBytes;
    private final long storageBytes;
    private final int pagesPerMonth;
    private final int questionsPerDay;
    private final int serverDiskPercent;

    LimitSettings(@Value("${gmshield.limits.file-size:100MB}") DataSize fileSize,
                  @Value("${gmshield.limits.storage:500MB}") DataSize storage,
                  @Value("${gmshield.limits.pages-per-month:500}") int pagesPerMonth,
                  @Value("${gmshield.limits.questions-per-day:50}") int questionsPerDay,
                  @Value("${gmshield.limits.server-disk-percent:85}") int serverDiskPercent) {
        if (fileSize.toBytes() < 1 || storage.toBytes() < 1 || pagesPerMonth < 1 || questionsPerDay < 1
                || serverDiskPercent < 1 || serverDiskPercent > 100) {
            throw new IllegalStateException("setting.invalid: GMSHIELD_LIMIT_FILE_SIZE, GMSHIELD_LIMIT_STORAGE,"
                    + " GMSHIELD_LIMIT_PAGES_PER_MONTH, GMSHIELD_LIMIT_QUESTIONS_PER_DAY,"
                    + " GMSHIELD_LIMIT_SERVER_DISK_PERCENT");
        }
        this.fileBytes = fileSize.toBytes();
        this.storageBytes = storage.toBytes();
        this.pagesPerMonth = pagesPerMonth;
        this.questionsPerDay = questionsPerDay;
        this.serverDiskPercent = serverDiskPercent;
    }

    public long fileBytes() {
        return fileBytes;
    }

    public long storageBytes() {
        return storageBytes;
    }

    public int pagesPerMonth() {
        return pagesPerMonth;
    }

    public int questionsPerDay() {
        return questionsPerDay;
    }

    public int serverDiskPercent() {
        return serverDiskPercent;
    }
}
