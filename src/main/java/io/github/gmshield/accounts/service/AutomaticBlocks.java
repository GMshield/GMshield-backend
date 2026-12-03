package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountBlockRow;
import io.github.gmshield.accounts.data.AccountBlockStore;
import io.github.gmshield.vault.service.IntegrityException;
import io.github.gmshield.vault.service.Vault;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The stored automatic blocks (Story 9.8), each under a seal of its own that includes the account's seal version. A row
 * counts only when its seal holds and its version is the one of the blocked account: any other ends nothing (AD-20).
 */
@Component
class AutomaticBlocks {

    static final String ENTITY = "account_block";
    static final Duration LENGTH = Duration.ofHours(24);
    private static final Logger log = LoggerFactory.getLogger(AutomaticBlocks.class);

    private final AccountBlockStore store;
    private final Vault vault;

    AutomaticBlocks(AccountBlockStore store, Vault vault) {
        this.store = store;
        this.vault = vault;
    }

    /** Stores the block of the account, blocked now at {@code sealVersion}, in the caller's transaction. */
    AutomaticBlock start(UUID accountId, int sealVersion, AutomaticBlock.Reason reason, Instant now) {
        AutomaticBlock block = new AutomaticBlock(reason.kind(), reason.count(), reason.events(), now, now.plus(LENGTH));
        String events = written(block.events());
        store.put(new AccountBlockRow(accountId, block.kind(), block.count(), events, block.startedAt(), block.endsAt(),
                sealVersion, vault.seal(ENTITY, accountId, sealed(block.kind(), block.count(), events,
                        block.startedAt(), block.endsAt(), sealVersion))));
        return block;
    }

    /** The automatic block this account is under, if any. */
    Optional<AutomaticBlock> of(Account account) {
        if (!Account.STATE_BLOCKED.equals(account.state())) {
            return Optional.empty();
        }
        return Optional.ofNullable(of(Map.of(account.id(), account.sealVersion())).get(account.id()));
    }

    /** The automatic blocks of these blocked accounts, each given with its checked seal version. */
    Map<UUID, AutomaticBlock> of(Map<UUID, Integer> sealVersions) {
        if (sealVersions.isEmpty()) {
            return Map.of();
        }
        Map<UUID, AutomaticBlock> found = new HashMap<>();
        for (AccountBlockRow row : store.of(sealVersions.keySet())) {
            try {
                vault.verifySeal(ENTITY, row.accountId(), row.seal(), sealed(row.kind(), row.count(), row.events(),
                        row.startedAt(), row.endsAt(), row.sealVersion()));
            } catch (IntegrityException edited) {
                log.atError().addKeyValue("accountId", row.accountId()).log("account.block_unreadable");
                continue;
            }
            if (row.sealVersion() == sealVersions.get(row.accountId())) {
                found.put(row.accountId(), new AutomaticBlock(row.kind(), row.count(), read(row.events()),
                        row.startedAt(), row.endsAt()));
            }
        }
        return found;
    }

    void remove(UUID accountId) {
        store.delete(accountId);
    }

    Collection<UUID> due(Instant now) {
        return store.due(now);
    }

    private static String[] sealed(String kind, long count, String events, Instant startedAt, Instant endsAt,
                                   int sealVersion) {
        return new String[] {kind, Long.toString(count), events, startedAt.toString(), endsAt.toString(),
            Integer.toString(sealVersion)};
    }

    /** {@code <epoch milliseconds>:<limit or nothing>}, joined by commas. */
    private static String written(List<AutomaticBlock.Event> events) {
        return events.stream().map(event -> event.at().toEpochMilli() + ":" + (event.limit() == null ? "" : event.limit()))
                .collect(Collectors.joining(","));
    }

    private static List<AutomaticBlock.Event> read(String events) {
        List<AutomaticBlock.Event> read = new ArrayList<>();
        for (String event : events.isEmpty() ? new String[0] : events.split(",")) {
            int colon = event.indexOf(':');
            String limit = event.substring(colon + 1);
            read.add(new AutomaticBlock.Event(Instant.ofEpochMilli(Long.parseLong(event.substring(0, colon))),
                    limit.isEmpty() ? null : limit));
        }
        return read;
    }
}
