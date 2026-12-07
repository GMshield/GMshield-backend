/**
 * The export of an account's data (Story 8.6 part B, LGPD's right to data portability): on the Account page the user
 * asks for one ZIP archive of what they put in, which a recorded backend process writes in the background straight into
 * the encrypted file store; one complete download, or 24 hours, removes it. It holds every artifact the account owns
 * with every version, every conversation with all its turns and their references, the list of materials, and every
 * stored dice roll, as UTF-8 JSON with a README; from part C also the account's details (never a credential), its
 * systems with their approved record types and terms, its campaigns with their scope settings, and the records it
 * corrected; never a material's original (downloaded from its page), extracted page
 * text, passages or index data. It is a module of its own because it reads four modules at once: {@code artifacts}
 * already uses {@code conversations}, so neither {@code accounts} nor {@code artifacts} could hold it without a cycle.
 * Its table {@code data_export} holds ids, a state, sizes and times only, through JDBC.
 */
@org.springframework.modulith.ApplicationModule(displayName = "Exports",
        allowedDependencies = {"shared :: service", "vault :: service", "library :: service", "artifacts :: service",
                "conversations :: service", "materials :: service", "accounts :: service", "knowledge :: service",
                "scope :: service"})
package io.github.gmshield.exports;
