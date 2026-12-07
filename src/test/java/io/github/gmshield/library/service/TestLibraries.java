package io.github.gmshield.library.service;

import io.github.gmshield.library.data.LibraryStore;
import io.github.gmshield.vault.service.Vault;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * A working library over a given store, for other modules' plain unit tests. The events it publishes (Story 4.1:
 * {@link SystemCreated}) go nowhere, or to {@code events} when given. {@link #starter} gives an owner the system and
 * campaign a first sign-in created until Story 10.5.
 */
public final class TestLibraries {

    /**
     * The starter library's names (Dalton, 2026-11-16), which the first-run guidance suggests from Story 10.5: a system,
     * then a campaign.
     */
    public static final Map<Language, List<String>> STARTER_NAMES = Map.of(
            Language.PT_BR, List.of("Sistema sem nome", "Primeira campanha"),
            Language.EN, List.of("Untitled system", "First campaign"));

    private TestLibraries() {
    }

    public static Library library(LibraryStore store, Vault vault, ObjectProvider<PlatformTransactionManager> transactions,
                                  ObjectProvider<Clock> clock) {
        return library(store, vault, transactions, clock, event -> { });
    }

    public static Library library(LibraryStore store, Vault vault, ObjectProvider<PlatformTransactionManager> transactions,
                                  ObjectProvider<Clock> clock, ApplicationEventPublisher events) {
        return new Library(store, vault, transactions, clock, events);
    }

    /**
     * For the owner of the work, what a first sign-in created until Story 10.5: a system and a campaign of it named in
     * {@code language}, the campaign current. Joins the caller's transaction when there is one. Answers the campaign.
     */
    public static Library.Campaign starter(Library library, Language language) {
        List<String> names = STARTER_NAMES.get(language);
        Library.GameSystem system = library.createSystem(new Library.SystemFields(names.get(0), null, null));
        return library.createCampaign(system.id(), names.get(1)).orElseThrow();
    }
}
