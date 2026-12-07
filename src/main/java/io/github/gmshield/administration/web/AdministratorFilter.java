package io.github.gmshield.administration.web;

import io.github.gmshield.accounts.service.Sessions;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The request edge of the administration routes (Story 9.1): only an administrator's session passes. Any other account's
 * request is {@code request.not_found} (404), whatever its method, path or parameters, exactly as for an unknown address;
 * without a session it ends with the session's problem. It runs before any controller reads the request.
 *
 * <p>From F15 an administrator administers only in a session signed in with Google: in a session signed in with a
 * password it is refused as any other account, and {@code administration.refused} is logged with the reason
 * {@code sign_in_method} and the account id only.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 31)
class AdministratorFilter extends OncePerRequestFilter {

    static final String ROUTES = "/api/v1/administration";
    static final String SESSION = "X-Session-Token";
    /** The request attribute with the administrator's account (Story 9.6), so no controller uses the token again. */
    static final String ACTOR = "io.github.gmshield.administration.actor";
    private static final Logger log = LoggerFactory.getLogger(AdministratorFilter.class);

    private final Sessions sessions;

    AdministratorFilter(Sessions sessions) {
        this.sessions = sessions;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The servlet path is decoded and normalised by the server, as for the other filters.
        String path = request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo());
        return !path.equals(ROUTES) && !path.startsWith(ROUTES + "/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            Sessions.SignedIn signedIn = sessions.signedIn(request.getHeader(SESSION));
            if (signedIn.needsGoogle()) {
                log.atInfo().addKeyValue("accountId", signedIn.account().id()).addKeyValue("reason", "sign_in_method")
                        .log("administration.refused");
            }
            if (!signedIn.administers()) {
                throw new ApiException(ApiProblem.forStatus(HttpStatus.NOT_FOUND.value()));
            }
            request.setAttribute(ACTOR, signedIn.account());
        } catch (ApiException refused) {
            request.setAttribute(ApiProblem.REQUEST_ATTRIBUTE, refused.problem());
            response.sendError(refused.problem().status());
            return;
        }
        chain.doFilter(request, response);
    }
}
