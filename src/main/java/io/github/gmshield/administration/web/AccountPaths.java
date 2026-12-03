package io.github.gmshield.administration.web;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** What the routes that change one account share (Stories 9.6 and 9.7). */
final class AccountPaths {

    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private AccountPaths() {
    }

    /** The id in the path; a text that is no UUID is {@code request.not_found}, as an unknown account. */
    static UUID id(String text) {
        if (!UUID_TEXT.matcher(text).matches()) {
            throw new ApiException(ApiProblem.forStatus(HttpStatus.NOT_FOUND.value()));
        }
        return UUID.fromString(text);
    }

    static ResponseEntity<Void> done() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
