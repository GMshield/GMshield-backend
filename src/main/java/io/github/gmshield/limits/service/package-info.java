/**
 * What other modules may use of {@code limits}: from Story 9.3, {@link io.github.gmshield.limits.service.UsageLimits},
 * which {@code materials} and {@code conversations} call. {@code jobs} reaches
 * {@link io.github.gmshield.limits.service.ModelProviders} and {@link io.github.gmshield.limits.service.ModelUsage} only
 * through its own {@code ModelChoices} and {@code UsageReports} interfaces.
 */
@org.springframework.modulith.NamedInterface("service")
package io.github.gmshield.limits.service;
