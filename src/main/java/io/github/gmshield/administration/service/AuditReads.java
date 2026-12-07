package io.github.gmshield.administration.service;

import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.audit.service.AuditEntry;
import io.github.gmshield.audit.service.AuditLog;
import io.github.gmshield.audit.service.AuditPage;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** The audit log as administrators read it (Story 9.1): its entries beside the current usernames of their accounts. */
@Service
public class AuditReads {

    private final AuditLog audit;
    private final Accounts accounts;

    AuditReads(AuditLog audit, Accounts accounts) {
        this.audit = audit;
        this.accounts = accounts;
    }

    /** One entry; a username is null when there is no such account (any more). */
    public record Item(AuditEntry entry, String actorUsername, String accountUsername) {
    }

    /** One page, newest first, and how many entries match in all. */
    public record Page(List<Item> items, long total) {

        public Page {
            items = List.copyOf(items);
        }
    }

    /** The entries with this action and concerning the account with this username, whatever its case (null: any). */
    public Page page(String action, String username, int offset, int limit) {
        UUID account = null;
        if (username != null) {
            Optional<UUID> found = accounts.idOfUsername(username);
            if (found.isEmpty()) {
                return new Page(List.of(), 0);
            }
            account = found.get();
        }
        AuditPage page = audit.page(action, account, offset, limit);
        Set<UUID> ids = new HashSet<>();
        for (AuditEntry entry : page.entries()) {
            ids.add(entry.actorId());
            ids.add(entry.accountId());
        }
        ids.remove(null);
        Map<UUID, String> usernames = accounts.usernames(ids);
        return new Page(page.entries().stream().map(entry -> new Item(entry, usernames.get(entry.actorId()),
                usernames.get(entry.accountId()))).toList(), page.total());
    }
}
