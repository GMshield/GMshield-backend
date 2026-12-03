/**
 * The audit log (Story 1.10, AD-30): an append-only record of security events, one row of {@code audit_entry} each,
 * with an id, the time, the action, who acted (Story 9.1), the account concerned, the trace id and a small JSON of safe
 * details. Nothing here updates or deletes a row, and no token, hash, email address, username or library content is
 * ever written. The database refuses a change (V64). {@code administration} shows the log to administrators.
 */
@org.springframework.modulith.ApplicationModule(displayName = "Audit", allowedDependencies = {"shared :: service"})
package io.github.gmshield.audit;
