package io.github.gmshield.limits.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.jobs.data.MutableClock;
import io.github.gmshield.limits.data.RateStore.Kind;
import io.lettuce.core.AclCategory;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.protocol.CommandType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

/** The request rates on a real Redis (Story 9.4): a burst, expiry, key names, and production's Redis account. */
@SpringBootTest(properties = {"GMSHIELD_MODE=test", "gmshield.jobs.sweep.enabled=false",
    "gmshield.materials.upload-sweep.enabled=false", "gmshield.materials.version-removal-sweep.enabled=false",
    "gmshield.library.deletion-sweep.enabled=false", "gmshield.exports.sweep.enabled=false",
    "gmshield.materials.index-retry-sweep.enabled=false",
    "gmshield.materials.index-count.enabled=false", "gmshield.limits.questions-per-day=50",
    "gmshield.files.dir=${java.io.tmpdir}/gmshield-limits-it"})
@ActiveProfiles("test-mode")
class RedisRateStoreIntegrationTest {

    @Autowired
    private RateStore store;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private LettuceConnectionFactory connections;

    @Test
    void aCounterIsNamedForItsSubjectAndExpiresWhenItWouldBeFullAgain() {
        String account = UUID.randomUUID().toString();
        String address = "0a".repeat(32);
        assertThat(store.take(Kind.ACCOUNT, account, 600)).isEmpty();
        assertThat(store.take(Kind.ADDRESS, address, 1200)).isEmpty();
        assertThat(expiry("gmshield:limit:rate:account:" + account)).isBetween(1L, 10_000L);
        assertThat(expiry("gmshield:limit:rate:address:" + address)).isBetween(1L, 10_000L);

        for (int i = 1; i < 600; i++) {
            assertThat(store.take(Kind.ACCOUNT, account, 600)).isEmpty();
        }
        assertThat(store.take(Kind.ACCOUNT, account, 600)).hasValueSatisfying(wait -> assertThat(wait)
                .isPositive().isLessThanOrEqualTo(Duration.ofSeconds(10)));
        assertThat(expiry("gmshield:limit:rate:account:" + account)).isBetween(40_000L, 60_000L);
    }

    @Test
    void twiceTheRateAtOnceServesExactlyTheRateAcrossTwoProcesses() throws Exception {
        String account = UUID.randomUUID().toString();
        RedisRateStore other = store(connections, Clock.systemUTC());
        ExecutorService threads = Executors.newFixedThreadPool(200);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Optional<Duration>>> answers = new ArrayList<>();
            for (int i = 0; i < 1200; i++) {
                RateStore process = i % 2 == 0 ? store : other;
                answers.add(threads.submit(() -> {
                    start.await();
                    return process.take(Kind.ACCOUNT, account, 600);
                }));
            }
            start.countDown();
            int served = 0;
            for (Future<Optional<Duration>> answer : answers) {
                served += answer.get(30, TimeUnit.SECONDS).isEmpty() ? 1 : 0;
            }
            assertThat(served).isEqualTo(600);
        } finally {
            threads.shutdownNow();
            other.close();
        }
    }

    @Test
    void aStepGivesBackASixthAndANewerProcessAppliesItsOwnRate() {
        String account = UUID.randomUUID().toString();
        MutableClock clock = new MutableClock(Instant.now());
        RedisRateStore process = store(connections, clock);
        for (int i = 0; i < 12; i++) {
            assertThat(process.take(Kind.ACCOUNT, account, 12)).isEmpty();
        }
        Duration wait = process.take(Kind.ACCOUNT, account, 12).orElseThrow();
        clock.advance(wait);
        assertThat(process.take(Kind.ACCOUNT, account, 12)).isEmpty();
        assertThat(process.take(Kind.ACCOUNT, account, 12)).isEmpty();
        assertThat(process.take(Kind.ACCOUNT, account, 12)).isPresent();

        RedisRateStore newer = store(connections, clock);
        clock.advance(Duration.ofSeconds(10));
        for (int i = 0; i < 10; i++) {
            assertThat(newer.take(Kind.ACCOUNT, account, 60)).as("a sixth of 60").isEmpty();
        }
        assertThat(newer.take(Kind.ACCOUNT, account, 60)).isPresent();
        process.close();
        newer.close();
    }

    @Test
    void productionsRedisAccountMayDoEverythingTheStoreDoes() {
        String user = "it-rates-" + UUID.randomUUID();
        // The rules of the backend's account in GMshield-pipeline deploy/data-credentials.sh.
        RedisClient client = (RedisClient) connections.getRequiredNativeClient();
        StatefulRedisConnection<String, String> administrator = client.connect();
        administrator.sync().aclSetuser(user, AclSetuserArgs.Builder.on().addPassword("it").resetKeys()
                .keyPattern("gmshield:*").resetChannels().channelPattern("gmshield:*").allCommands()
                .removeCategory(AclCategory.ADMIN).removeCategory(AclCategory.DANGEROUS).addCommand(CommandType.INFO));
        RedisStandaloneConfiguration own = new RedisStandaloneConfiguration(connections.getHostName(),
                connections.getPort());
        own.setUsername(user);
        own.setPassword("it");
        LettuceConnectionFactory limited = new LettuceConnectionFactory(own);
        limited.start();
        RedisRateStore restricted = store(limited, Clock.systemUTC());
        try {
            String account = UUID.randomUUID().toString();
            for (int i = 0; i < 6; i++) {
                assertThat(restricted.take(Kind.ACCOUNT, account, 6)).isEmpty();
            }
            assertThat(restricted.take(Kind.ACCOUNT, account, 6)).isPresent();
            assertThat(administrator.sync().aclLog().toString()).doesNotContain(user);
        } finally {
            restricted.close();
            limited.destroy();
            administrator.sync().aclDeluser(user);
            administrator.close();
        }
    }

    @Test
    void withoutRedisACallFailsInsteadOfWaiting() {
        LettuceConnectionFactory nowhere = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(connections.getHostName(), 1));
        nowhere.start();
        RedisRateStore down = store(nowhere, Clock.systemUTC());
        try {
            long started = System.nanoTime();
            assertThatThrownBy(() -> down.take(Kind.ACCOUNT, UUID.randomUUID().toString(), 600))
                    .isInstanceOf(RuntimeException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        } finally {
            down.close();
            nowhere.destroy();
        }
    }

    @Test
    void aRedisThatStopsAnsweringFailsACallInAboutASecondAndCountsAgainAfterwards() throws Exception {
        RedisRateStore connected = store(connections, Clock.systemUTC());
        String account = UUID.randomUUID().toString();
        RedisClient client = (RedisClient) connections.getRequiredNativeClient();
        try (StatefulRedisConnection<String, String> administrator = client.connect()) {
            for (int i = 0; i < 5; i++) {
                assertThat(connected.take(Kind.ACCOUNT, account, 6)).isEmpty();
            }
            administrator.sync().clientPause(3_000);
            long paused = System.nanoTime();
            // Another account: its paused command may still run once Redis answers again.
            assertThatThrownBy(() -> connected.take(Kind.ACCOUNT, UUID.randomUUID().toString(), 6))
                    .isInstanceOf(RuntimeException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - paused))
                    .isBetween(Duration.ofMillis(800), Duration.ofMillis(2_000));

            // Answered only once the pause is over.
            administrator.sync().ping();
            assertThat(connected.take(Kind.ACCOUNT, account, 6)).isEmpty();
            assertThat(connected.take(Kind.ACCOUNT, account, 6)).isPresent();
        } finally {
            connected.close();
        }
    }

    private static RedisRateStore store(LettuceConnectionFactory factory, Clock clock) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("redis", factory);
        beans.addBean("clock", clock);
        return new RedisRateStore(beans.getBeanProvider(LettuceConnectionFactory.class),
                beans.getBeanProvider(Clock.class));
    }

    private long expiry(String key) {
        return redis.getExpire(key, TimeUnit.MILLISECONDS);
    }
}
