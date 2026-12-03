package io.github.gmshield.limits.web;

import io.github.gmshield.accounts.service.ClientAddress;
import io.github.gmshield.limits.service.RequestRates;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Counts each {@code /api/v1} request against the request rates (Story 9.4) and ends it with
 * {@code limit.request_rate} (429, with {@code Retry-After}) above them. {@code /api/v1/version}, the health path, is not
 * counted. It runs after the service credential is checked, so {@code X-Client-Address} can be trusted, and before any
 * other filter or controller reads the request.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 23)
class RequestRateFilter extends OncePerRequestFilter {

    static final String PUBLIC_API = "/api/v1";
    static final String HEALTH = "/api/v1/version";
    static final String SESSION = "X-Session-Token";
    static final String WAIT = "retryAfterSeconds";

    private final RequestRates rates;

    RequestRateFilter(RequestRates rates) {
        this.rates = rates;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The servlet path is decoded and normalised by the server, as for the other filters.
        String path = request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo());
        return path.equals(HEALTH) || (!path.equals(PUBLIC_API) && !path.startsWith(PUBLIC_API + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            rates.count(ClientAddress.of(request.getHeader(ClientAddress.HEADER)), request.getHeader(SESSION));
        } catch (ApiException refused) {
            request.setAttribute(ApiProblem.REQUEST_ATTRIBUTE, refused.problem());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(refused.problem().params().get(WAIT)));
            response.sendError(refused.problem().status());
            return;
        }
        chain.doFilter(request, response);
    }
}
