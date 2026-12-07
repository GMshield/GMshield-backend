/**
 * What other modules may use of {@code accounts}: from Story 8.6 part C the data export reads the owner's account
 * ({@link io.github.gmshield.accounts.service.Accounts#byId}) for its {@code account.json}; from Story 9.2
 * {@code limits} reads an account's tier ({@link io.github.gmshield.accounts.service.Accounts#sealedTier}).
 */
@org.springframework.modulith.NamedInterface("service")
package io.github.gmshield.accounts.service;
