package io.github.gmshield.materials.service;

import io.github.gmshield.shared.service.OwnerContext;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Warms the reads of the materials list (every state, and the upload tray's states) once at start, before the web server opens its port: their JPA queries are prepared on
 * first use, and the first page after a start used to ask for them all at once and wait 3 to 4 s, past the
 * frontend's 2 s limit (seen 2026-12-01; after the warm-ups, 0.2 to 0.35 s). The reads run for a random owner that holds nothing, so nothing is found and
 * nothing is written. Logs {@code warm_up.done} with the milliseconds, or {@code warm_up.failed} with the failure's
 * class; never throws, so it never fails the start (it delays it by its own time). Switched off by
 * {@code gmshield.materials.warm-up.enabled=false} ({@code application-unit.yaml}: the unit tests have no database).
 */
@Component
@ConditionalOnProperty(name = "gmshield.materials.warm-up.enabled", havingValue = "true", matchIfMissing = true)
class MaterialsWarmUp implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(MaterialsWarmUp.class);

    private final Materials materials;

    MaterialsWarmUp(Materials materials) {
        this.materials = materials;
    }

    @Override
    public void afterSingletonsInstantiated() {
        long started = System.nanoTime();
        try {
            OwnerContext.runAs(UUID.randomUUID(), () -> {
                materials.list(null, null, 0, 20);
                materials.list(List.of("uploading", "waiting", "processing"), null, 0, 50);
            });
            log.atInfo().addKeyValue("module", "materials").addKeyValue("ms", (System.nanoTime() - started) / 1_000_000)
                    .log("warm_up.done");
        } catch (RuntimeException failed) {
            log.atWarn().addKeyValue("module", "materials").addKeyValue("failure", failed.getClass().getSimpleName())
                    .log("warm_up.failed");
        }
    }
}
