/**
 * Limits (Story 2.10, AD-18): the one owner of the model setting. It reads the active provider and its model id per
 * tier from the deployment's settings ({@link io.github.gmshield.limits.service.ModelSettings}) and resolves the
 * provider, model and tier of each attempt of a job that calls a model ({@link
 * io.github.gmshield.limits.service.ModelProviders}, the {@code jobs} module's {@code ModelChoices}). From Story 2.4 it
 * records the usage of each model call once by its call id ({@link io.github.gmshield.limits.service.ModelUsage}, the
 * {@code jobs} module's {@code UsageReports}). From Story 9.2 an attempt's tier follows the tier of the owner's
 * account, read sealed from {@code accounts} at each claim, and each call is priced in US dollars when it is recorded,
 * with monthly totals per account and for the installation. There is no fallback provider. From Story 8.7 it implements
 * {@link io.github.gmshield.library.service.SystemDeletionHandler}: an account's deletion removes the owner's usage
 * rows and cost totals. From Story 9.3 it counts the use of each account and refuses what passes a limit of an ordinary
 * one ({@link io.github.gmshield.limits.service.UsageLimits}). {@code materials} and {@code conversations} call it, and it
 * never depends on them: how much an owner stores comes through its own
 * {@link io.github.gmshield.limits.service.StoredBytes}, which {@code materials} implements. From Story 9.4 it counts the
 * requests of each account and each visitor address and refuses those above the rate ({@link
 * io.github.gmshield.limits.service.RequestRates}, at the request edge {@code limits.web.RequestRateFilter}).
 * From Story 9.8 it counts what an ordinary account does past its limits and asks {@code accounts} to block it
 * ({@link io.github.gmshield.limits.service.AbuseEvents}).
 * From Story 9.9 an administrator changes the limits, the thresholds and the spending ceiling, audited
 * ({@link io.github.gmshield.limits.service.Settings}).
 * From Story 9.10 every account gets the lightweight model while this month's cost is at the ceiling
 * ({@link io.github.gmshield.limits.service.SpendingCeiling}).
 */
@org.springframework.modulith.ApplicationModule(displayName = "Limits",
        allowedDependencies = {"shared :: service", "accounts :: service", "audit :: service", "jobs :: service", "library :: service"})
package io.github.gmshield.limits;
