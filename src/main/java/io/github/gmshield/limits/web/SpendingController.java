package io.github.gmshield.limits.web;

import io.github.gmshield.limits.service.SpendingCeiling;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Whether the monthly spending ceiling is reached (Story 9.10), for any signed-in account and with no amount. The session
 * is checked by the request edge ({@code accounts.web}).
 */
@RestController
@Tag(name = "account")
class SpendingController {

    static final String SPENDING = "/api/v1/spending";

    private final SpendingCeiling ceiling;

    SpendingController(SpendingCeiling ceiling) {
        this.ceiling = ceiling;
    }

    @Schema(name = "Spending", requiredProperties = {"ceilingReachedUntil"})
    record SpendingView(
            @Schema(description = "While the ceiling is reached, the end of the month (UTC), when it ends by itself; null"
                    + " when it is not reached", nullable = true) Instant ceilingReachedUntil) {
    }

    @GetMapping(path = SPENDING, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "getSpending", summary = "Whether the installation's monthly spending ceiling is reached, so"
            + " that every account uses the lightweight model (contract 1.86.0). It names no amount. session.required (401)"
            + " without a session, session.renewal_required (401) when the token must be renewed first",
            parameters = @Parameter(name = "X-Session-Token", in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<SpendingView> spending() {
        SpendingCeiling.Spending now = ceiling.now();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new SpendingView(now.reached() ? now.monthEnds() : null));
    }
}
