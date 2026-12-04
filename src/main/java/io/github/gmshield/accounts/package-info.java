/**
 * Accounts and sessions: sign-in with Google, run by the backend itself (OIDC code flow with PKCE behind
 * a 10-minute attempt; Story 1.9), sealed accounts whose username, email address and Google id are
 * encrypted through {@code vault}, and Redis sessions that rotate, time out and end on token reuse, which
 * is written to {@code audit} (Story 1.10). A first sign-in creates the account alone, its first-run guidance
 * open (Story 10.5; until then its starter library came with it), and the library routes take their owner from the
 * session here (Story 1.11). Password sign-up confirms its address through a one-use link sent by mail, and its passwords
 * are hashed through {@code vault} (Story 8.1). The configured first administrator joins the allowlist here
 * (Story 9.1). The only module that changes an account's tier, state or credentials (AD-20).
 */
@org.springframework.modulith.ApplicationModule(displayName = "Accounts",
        allowedDependencies = {"shared :: service", "vault :: service", "audit :: service", "library :: service"})
package io.github.gmshield.accounts;
