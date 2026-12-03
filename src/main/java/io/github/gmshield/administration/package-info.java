/**
 * What administrators see and do (Story 9.1; AD-30): the audit log and, from Story 9.5, the
 * accounts and the server, in numbers. Every route is under
 * {@code /api/v1/administration} and exists for administrators only ({@code AdministratorFilter}). It never depends on
 * {@code vault} or on a module that holds a library, so no content can reach an administrator; usernames come decrypted
 * from {@code accounts}, and no email address is ever read. Of {@code jobs} it may use
 * {@link io.github.gmshield.jobs.service.JobCounts} only ({@code ModuleBoundaryTest}).
 */
@org.springframework.modulith.ApplicationModule(displayName = "Administration",
        allowedDependencies = {"shared :: service", "accounts :: service", "audit :: service",
            "limits :: service", "jobs :: service"})
package io.github.gmshield.administration;
