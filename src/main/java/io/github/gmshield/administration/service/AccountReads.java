package io.github.gmshield.administration.service;

import io.github.gmshield.accounts.service.AccountList;
import io.github.gmshield.limits.service.UsageFigures;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** The accounts as administrators read them (Story 9.5): each beside what it uses, in numbers. */
@Service
public class AccountReads {

    private final AccountList accounts;
    private final UsageFigures usage;

    AccountReads(AccountList accounts, UsageFigures usage) {
        this.accounts = accounts;
        this.usage = usage;
    }

    /** One account and what it uses. */
    public record Item(AccountList.Item account, UsageFigures.Figures use) {
    }

    /** One page, newest first, and how many accounts match in all. */
    public record Page(List<Item> items, long total) {

        public Page {
            items = List.copyOf(items);
        }
    }

    /** The accounts with this username, whatever its case, tier and state (null: any). */
    public Page page(String username, String tier, String state, int offset, int limit) {
        AccountList.Page page = accounts.page(username, tier, state, offset, limit);
        Map<UUID, UsageFigures.Figures> use = usage.ofAccounts(page.items().stream().map(AccountList.Item::id).toList());
        return new Page(page.items().stream().map(account -> new Item(account, use.get(account.id()))).toList(),
                page.total());
    }
}
