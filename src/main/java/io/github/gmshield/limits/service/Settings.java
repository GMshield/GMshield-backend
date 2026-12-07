package io.github.gmshield.limits.service;

import io.github.gmshield.accounts.service.Administrators;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.limits.data.AbuseEventStore.Kind;
import io.github.gmshield.limits.data.SettingRow;
import io.github.gmshield.limits.data.SettingStore;
import io.github.gmshield.shared.service.OwnerContext;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The limits, thresholds and spending ceiling in force (Story 9.9): the stored value of each, else the start-up setting.
 * Nothing is cached, so a change applies from the next reading. A row that cannot be a value fails the reading: no limit
 * is ever skipped.
 */
@Service
public class Settings {

    static final String AUDIT_CHANGED = "setting.changed";
    private static final String REFUSED = "setting.refused";

    private final LimitSettings limits;
    private final AbuseSettings blocks;
    private final SettingStore store;
    private final Administrators administrators;
    private final AuditLog audit;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    Settings(LimitSettings limits, AbuseSettings blocks, SettingStore store, Administrators administrators,
             AuditLog audit, ObjectProvider<PlatformTransactionManager> transactions) {
        this.limits = limits;
        this.blocks = blocks;
        this.store = store;
        this.administrators = administrators;
        this.audit = audit;
        this.transactions = transactions;
    }

    /** A setting: its value in force and its default, null for none, and its version (0 while never changed). */
    public record Item(String name, Long value, Long defaultValue, long version) {
    }

    /** A change asked for: the new value, null for none, over the version it was read at. */
    public record Change(String name, BigInteger value, long version) {
    }

    /** Every value as it was at one moment. */
    final class Reading {

        private final Map<Setting, SettingRow> rows;

        private Reading(Map<Setting, SettingRow> rows) {
            this.rows = rows;
        }

        long fileBytes() {
            return number(Setting.FILE_SIZE);
        }

        long storageBytes() {
            return number(Setting.STORAGE);
        }

        long pagesPerMonth() {
            return number(Setting.PAGES);
        }

        long questionsPerDay() {
            return number(Setting.QUESTIONS);
        }

        AbuseSettings.Threshold threshold(Kind kind) {
            Setting window = Setting.window(kind);
            return new AbuseSettings.Threshold(Math.toIntExact(number(Setting.count(kind))),
                    rows.containsKey(window) ? Duration.ofSeconds(number(window)) : blocks.of(kind).window());
        }

        Long value(Setting setting) {
            SettingRow row = rows.get(setting);
            return row == null ? startUp(setting) : row.value();
        }

        /** The value of a setting that always has one: every one but the ceiling. */
        private long number(Setting setting) {
            return Objects.requireNonNull(value(setting), "only the ceiling may have no value");
        }

        private long version(Setting setting) {
            SettingRow row = rows.get(setting);
            return row == null ? 0 : row.version();
        }

        private List<Item> items() {
            return Arrays.stream(Setting.values()).map(setting -> new Item(setting.code(), value(setting),
                    startUp(setting), version(setting))).toList();
        }
    }

    /** Reads every value, in the caller's transaction if there is one. */
    Reading read() {
        Map<Setting, SettingRow> rows = new EnumMap<>(Setting.class);
        for (SettingRow row : store.all()) {
            // A name from a later release is none of this one's.
            Setting.of(row.name()).ifPresent(setting -> {
                if (row.value() == null ? !setting.optional()
                        : row.value() < setting.least() || row.value() > setting.most()) {
                    throw new IllegalStateException("limit.setting_unreadable: " + setting.code());
                }
                rows.put(setting, row);
            });
        }
        return new Reading(rows);
    }

    /** Every setting with its value in force, its default and its version. */
    public List<Item> all() {
        return read().items();
    }

    /**
     * Makes every change or none, each with its audit entry, and answers the settings after it. A change to the value in
     * force writes nothing. {@code request.not_found} when the actor is no longer an administrator;
     * {@code request.stale_version} for a version the setting has left; {@code request.invalid} for a value it cannot
     * have, and for no change, an unknown setting or one named twice.
     */
    public List<Item> change(UUID actorId, List<Change> changes) {
        Map<Setting, Change> asked = new EnumMap<>(Setting.class);
        for (Change change : changes) {
            Setting setting = Setting.of(change.name()).orElseThrow(SettingProblems::malformed);
            if (asked.put(setting, change) != null) {
                throw SettingProblems.malformed();
            }
        }
        if (asked.isEmpty()) {
            throw SettingProblems.malformed();
        }
        return OwnerContext.callAs(actorId, () -> Objects.requireNonNull(
                new TransactionTemplate(transactions.getObject()).execute(status -> saved(actorId, asked))));
    }

    private List<Item> saved(UUID actorId, Map<Setting, Change> asked) {
        administrators.requireUnderLock(actorId, REFUSED);
        Reading before = read();
        asked.forEach((setting, change) -> {
            if (change.version() != before.version(setting)) {
                throw SettingProblems.stale(setting);
            }
        });
        Map<Setting, Long> changed = new EnumMap<>(Setting.class);
        asked.forEach((setting, change) -> {
            if (!same(change.value(), before.value(setting))) {
                changed.put(setting, checked(setting, change.value()));
            }
        });
        checkTogether(before, changed);
        changed.forEach((setting, value) -> {
            if (!store.put(setting.code(), value, before.version(setting))) {
                throw SettingProblems.stale(setting);
            }
            Map<String, Object> details = new HashMap<>(Map.of("name", setting.code()));
            putIfAny(details, "old", before.value(setting));
            putIfAny(details, "new", value);
            audit.appendBy(actorId, AUDIT_CHANGED, null, details);
        });
        return read().items();
    }

    private static void putIfAny(Map<String, Object> details, String name, Long value) {
        if (value != null) {
            details.put(name, value);
        }
    }

    private static boolean same(BigInteger asked, Long inForce) {
        return asked == null || inForce == null ? asked == null && inForce == null
                : asked.equals(BigInteger.valueOf(inForce));
    }

    private static Long checked(Setting setting, BigInteger value) {
        if (value == null) {
            if (!setting.optional()) {
                throw SettingProblems.invalid(setting, SettingProblems.NOT_WHOLE);
            }
            return null;
        }
        if (value.compareTo(BigInteger.valueOf(setting.least())) < 0) {
            throw SettingProblems.invalid(setting, SettingProblems.TOO_SMALL);
        }
        if (value.compareTo(BigInteger.valueOf(setting.most())) > 0) {
            throw SettingProblems.invalid(setting, SettingProblems.TOO_LARGE);
        }
        long whole = value.longValueExact();
        if (setting.window() && whole % Setting.MINUTE != 0) {
            throw SettingProblems.invalid(setting, SettingProblems.NOT_WHOLE);
        }
        return whole;
    }

    /** The rules across two values, as they would be after the save, when one of the two changes. */
    private static void checkTogether(Reading before, Map<Setting, Long> changed) {
        if (after(before, changed, Setting.FILE_SIZE) > after(before, changed, Setting.STORAGE)) {
            refuse(changed, Setting.FILE_SIZE, SettingProblems.OVER_STORAGE);
            refuse(changed, Setting.STORAGE, SettingProblems.UNDER_FILE_SIZE);
        }
        if (after(before, changed, Setting.RATE_COUNT) > after(before, changed, Setting.RATE_WINDOW) / Setting.MINUTE) {
            refuse(changed, Setting.RATE_COUNT, SettingProblems.NEVER_REACHED);
            refuse(changed, Setting.RATE_WINDOW, SettingProblems.NEVER_REACHED);
        }
    }

    private static void refuse(Map<Setting, Long> changed, Setting setting, String reason) {
        if (changed.containsKey(setting)) {
            throw SettingProblems.invalid(setting, reason);
        }
    }

    private static long after(Reading before, Map<Setting, Long> changed, Setting setting) {
        return Objects.requireNonNull(changed.containsKey(setting) ? changed.get(setting) : before.value(setting),
                "only the ceiling may have no value");
    }

    private Long startUp(Setting setting) {
        return switch (setting) {
            case FILE_SIZE -> limits.fileBytes();
            case STORAGE -> limits.storageBytes();
            case PAGES -> (long) limits.pagesPerMonth();
            case QUESTIONS -> (long) limits.questionsPerDay();
            case LIMIT_COUNT -> (long) blocks.of(Kind.LIMIT).count();
            case LIMIT_WINDOW -> blocks.of(Kind.LIMIT).window().toSeconds();
            case UPLOAD_COUNT -> (long) blocks.of(Kind.UPLOAD).count();
            case UPLOAD_WINDOW -> blocks.of(Kind.UPLOAD).window().toSeconds();
            case RATE_COUNT -> (long) blocks.of(Kind.RATE).count();
            case RATE_WINDOW -> blocks.of(Kind.RATE).window().toSeconds();
            case SPENDING_CEILING -> null;
        };
    }
}
