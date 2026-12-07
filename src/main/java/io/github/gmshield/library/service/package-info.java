/**
 * What other modules may use of {@code library}: {@code accounts} reads the interface's {@link
 * io.github.gmshield.library.service.Language} (until Story 10.5 it created a first sign-in's starter library); {@code scope}
 * and {@code conversations} read a campaign with its system; {@code materials} checks a campaign or a system and, from
 * Story 3.1, reads the campaign ids of a system. From Story 3.1 part B, {@code materials} and {@code conversations}
 * implement {@link io.github.gmshield.library.service.SystemDeletionHandler}: their part of a system's deletion. From
 * Story 4.1, {@code knowledge} listens to {@link io.github.gmshield.library.service.SystemCreated} (the core record types
 * of a new system), checks a system before reading its record types, and has its own deletion handler. From Story 8.7,
 * {@code jobs}, {@code limits} and {@code exports} have deletion handlers too, for an account's deletion, which
 * {@code accounts} starts ({@link io.github.gmshield.library.service.SystemDeletion#deleteAccount}) and ends through the
 * {@link io.github.gmshield.library.service.AccountRemoval} port it implements.
 */
@org.springframework.modulith.NamedInterface("service")
package io.github.gmshield.library.service;
