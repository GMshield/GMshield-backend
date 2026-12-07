package io.github.gmshield.exports.service;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the {@link DataExports} sweep every {@code gmshield.exports.sweep-every} (1 min), the first time right after the
 * start, so an export the backend stopped in is prepared again after a restart and an export past its time goes; and
 * runs one export's pass at once after the request that started it commits ({@link #once}). Switched off, one-shot
 * passes included, by {@code gmshield.exports.sweep.enabled=false} ({@code application-unit.yaml}, and the integration
 * tests, which drive the passes themselves).
 *
 * <p>An archive of several hundred MiB takes a while: the passes and the sweeps run one at a time on this class's own
 * thread ({@code gmshield-export}), never on the application's task scheduler, which the other sweeps share. At most
 * {@value #QUEUED} wait behind the one running; one more is dropped, which loses nothing: the next sweep passes every
 * export still preparing.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "gmshield.exports.sweep.enabled", havingValue = "true", matchIfMissing = true)
class DataExportSweepSchedule implements DisposableBean {

    static final int QUEUED = 8;

    private final ObjectProvider<DataExports> exports;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(QUEUED), task -> {
                Thread thread = new Thread(task, "gmshield-export");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    DataExportSweepSchedule(ObjectProvider<DataExports> exports) {
        this.exports = exports;
    }

    @Scheduled(fixedDelayString = "${gmshield.exports.sweep-every}")
    void run() {
        worker.execute(() -> exports.getObject().sweep());
    }

    /** Runs {@code pass} once, as soon as the export thread is free. */
    void once(Runnable pass) {
        worker.execute(pass);
    }

    @Override
    public void destroy() {
        worker.shutdownNow();
    }
}
