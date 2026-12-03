package io.github.gmshield.accounts.service;

import io.github.gmshield.accounts.data.AccountActivityStore;
import io.github.gmshield.accounts.data.AccountRow;
import io.github.gmshield.accounts.data.AccountStore;
import io.github.gmshield.accounts.data.ListedAccountRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Every account as administrators read it (Story 9.5): no email address is decrypted. */
@Service
public class AccountList {

    private static final Set<String> TIERS = Set.of(Account.TIER_ORDINARY, Account.TIER_ALLOWLISTED);
    private static final Set<String> STATES = Set.of(Account.STATE_ACTIVE, Account.STATE_UNCONFIRMED,
            Account.STATE_BLOCKED, Account.STATE_DELETING);

    private final AccountStore store;
    private final AccountActivityStore activity;
    private final Accounts accounts;
    private final AutomaticBlocks blocks;

    AccountList(AccountStore store, AccountActivityStore activity, Accounts accounts, AutomaticBlocks blocks) {
        this.blocks = blocks;
        this.store = store;
        this.activity = activity;
        this.accounts = accounts;
    }

    /**
     * One account. The username, tier and state are null when its seal fails; the username also while it is being
     * deleted. {@code lastActivityAt} is null until its first signed-in request since Story 9.5;
     * {@code automaticBlock} unless it is blocked automatically (Story 9.8).
     */
    public record Item(UUID id, String username, String tier, String state, Instant createdAt, Instant lastActivityAt,
                       AutomaticBlock automaticBlock) {
    }

    /** One page, newest first, and how many accounts match in all. */
    public record Page(List<Item> items, long total) {

        public Page {
            items = List.copyOf(items);
        }
    }

    public static boolean validTier(String tier) {
        return TIERS.contains(tier);
    }

    public static boolean validState(String state) {
        return STATES.contains(state);
    }

    /**
     * The accounts with this username, whatever its case, tier and state (null: any). Tier and state filter by the
     * stored words, so a row whose seal fails is listed under the words it claims, and shows none of them.
     */
    public Page page(String username, String tier, String state, int offset, int limit) {
        UUID id = null;
        if (username != null) {
            Optional<UUID> found = accounts.idOfUsername(username);
            if (found.isEmpty()) {
                return new Page(List.of(), 0);
            }
            id = found.get();
        }
        List<ListedAccountRow> rows = store.page(id, tier, state, offset, limit);
        Map<UUID, Instant> times = activity.of(rows.stream().map(listed -> listed.row().id()).toList());
        Map<UUID, Accounts.SealedName> names = new HashMap<>();
        Map<UUID, Integer> blocked = new HashMap<>();
        for (ListedAccountRow listed : rows) {
            AccountRow row = listed.row();
            Optional<Accounts.SealedName> checked = accounts.usernameOfSealed(row);
            checked.ifPresent(name -> names.put(row.id(), name));
            if (checked.isPresent() && Account.STATE_BLOCKED.equals(row.state())) {
                blocked.put(row.id(), row.sealVersion());
            }
        }
        Map<UUID, AutomaticBlock> automatic = blocks.of(blocked);
        List<Item> items = new ArrayList<>();
        for (ListedAccountRow listed : rows) {
            UUID account = listed.row().id();
            Accounts.SealedName name = names.get(account);
            boolean shown = name != null;
            items.add(new Item(account, shown ? name.username() : null, shown ? listed.row().tier() : null,
                    shown ? listed.row().state() : null, listed.createdAt(), times.get(account),
                    automatic.get(account)));
        }
        return new Page(items, store.count(id, tier, state));
    }
}
