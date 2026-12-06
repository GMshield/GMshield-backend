package io.github.gmshield.vault.service;

import io.github.gmshield.shared.service.StartupSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * The master key's replacement at start (F6). Every start checks each stored data key against the keys it holds and
 * wraps a key that opens only under the previous master key ({@code GMSHIELD_VAULT_PREVIOUS_MASTER_KEY}) again under the
 * master key ({@link DataKeys#rewrapAll}); a crash midway is finished by the next start. It logs one line,
 * {@code vault.master_rewrapped}, with counts only: {@code rewrapped}, {@code current}, {@code left} (still under the
 * previous key only), {@code unreadable} (under no key held), {@code gone} (deleted meanwhile), whether a previous key is
 * held ({@code previousKey}), whether anything could be written ({@code write}) and how many {@code vault.data_key_failed}
 * lines were left out ({@code failedLinesOmitted}: only the first {@value DataKeys#FAILED_LINES} of a pass are logged). The previous key can be removed once a
 * start reports {@code left=0} and {@code unreadable=0}. When some rows open under no key held (the previous key removed
 * too early, a wrong key), one more line, {@code vault.master_key_mismatch}, gives their count: the start goes on, the
 * other accounts work, and the affected ones fail with {@code vault.data_key_failed} until the key is put back.
 *
 * <p>The restore check ({@code restore-check} profile) writes nothing: a key under the previous master key counts as
 * readable ({@code left}). The pass never fails the start: a failure is logged as {@code vault.master_rewrap_failed}
 * with its type only. Switched off by {@code gmshield.vault.master-rewrap.enabled=false}: in {@code application-unit.yaml}
 * (the unit tests have no database) and in {@code application-test-mode.yaml} (test mode's keys are random at each start,
 * so they never open the rows an earlier start left in a shared database); the tests that exercise it turn it on.
 */
@Component
@ConditionalOnProperty(name = "gmshield.vault.master-rewrap.enabled", havingValue = "true", matchIfMissing = true)
class MasterKeyRewrap {

    private static final Logger log = LoggerFactory.getLogger(MasterKeyRewrap.class);

    private final DataKeys dataKeys;
    private final boolean write;

    MasterKeyRewrap(DataKeys dataKeys, Environment environment) {
        this.dataKeys = dataKeys;
        this.write = !environment.matchesProfiles(StartupSettings.RESTORE_CHECK_PROFILE);
    }

    @EventListener(ApplicationReadyEvent.class)
    void atStart() {
        try {
            run();
        } catch (RuntimeException failure) {
            log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("vault.master_rewrap_failed");
        }
    }

    /** One pass, as the class says; answers its counts. */
    DataKeys.RewrapCounts run() {
        DataKeys.RewrapCounts counts = dataKeys.rewrapAll(write);
        boolean previousKey = dataKeys.hasPreviousMaster();
        log.atInfo().addKeyValue("rewrapped", counts.rewrapped()).addKeyValue("current", counts.current())
                .addKeyValue("left", counts.left()).addKeyValue("unreadable", counts.unreadable())
                .addKeyValue("gone", counts.gone()).addKeyValue("previousKey", previousKey)
                .addKeyValue("write", write)
                .addKeyValue("failedLinesOmitted", Math.max(0, counts.unreadable() - DataKeys.FAILED_LINES))
                .log("vault.master_rewrapped");
        if (counts.unreadable() > 0) {
            log.atWarn().addKeyValue("unreadable", counts.unreadable()).addKeyValue("previousKey", previousKey)
                    .log("vault.master_key_mismatch");
        }
        return counts;
    }
}
