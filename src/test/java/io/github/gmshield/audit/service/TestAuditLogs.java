package io.github.gmshield.audit.service;

import io.github.gmshield.audit.data.AuditStore;
import java.time.Clock;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** An {@link AuditLog} over a store, for tests of other modules that start no application. */
public final class TestAuditLogs {

    private TestAuditLogs() {
    }

    public static AuditLog over(AuditStore store, Clock clock) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("clock", clock);
        return new AuditLog(store, beans.getBeanProvider(Clock.class));
    }
}
