package io.github.gmshield.limits.service;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.accounts.service.Accounts;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.ModelChoice;
import io.github.gmshield.jobs.service.ModelChoices;
import io.github.gmshield.jobs.service.ModelRefused;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * The model of each attempt of a job that calls one (Story 2.10, AD-18): the active provider, with its model for the tier
 * of the job's owner (Story 9.2): {@code full} for an allowlisted account, {@code lightweight} for an ordinary one, and
 * {@code lightweight} for every account while the spending ceiling is reached (Story 9.10). Asked again at every claim, so
 * a change of the account's tier, of the ceiling, or of the setting (and a restart), applies from the next claim. An owner
 * whose account is missing or unreadable, or a model without a price, gets no model ({@link ModelRefused}); there is no
 * fallback. A ceiling or a cost that cannot be read fails the claim, so the full model is never given by mistake.
 */
@Service
public class ModelProviders implements ModelChoices {

    static final String ACCOUNT_UNREADABLE = "account_unreadable";
    static final String PRICE_MISSING = "price_missing";

    private final ModelSettings settings;
    private final Accounts accounts;
    private final ModelPrices prices;
    private final SpendingCeiling ceiling;

    ModelProviders(ModelSettings settings, Accounts accounts, ModelPrices prices, SpendingCeiling ceiling) {
        this.settings = settings;
        this.accounts = accounts;
        this.prices = prices;
        this.ceiling = ceiling;
    }

    @Override
    public ModelChoice resolve(JobRef job) {
        String own = accounts.sealedTier(job.ownerId()).flatMap(ModelProviders::modelTier)
                .orElseThrow(() -> new ModelRefused(ACCOUNT_UNREADABLE));
        String tier = ceiling.now().reached() ? ModelSettings.LIGHTWEIGHT : own;
        ModelChoice choice = new ModelChoice(settings.provider(), settings.model(tier), tier);
        if (prices.inForce(choice.provider(), choice.model()).isEmpty()) {
            throw new ModelRefused(PRICE_MISSING);
        }
        return choice;
    }

    private static Optional<String> modelTier(String accountTier) {
        return switch (accountTier) {
            // Story 10.4: the sample library is read once, by the setup, with the full model.
            case Account.TIER_ALLOWLISTED, Account.TIER_RESERVED -> Optional.of(ModelSettings.FULL);
            case Account.TIER_ORDINARY -> Optional.of(ModelSettings.LIGHTWEIGHT);
            default -> Optional.empty();
        };
    }
}
