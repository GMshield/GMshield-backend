package io.github.gmshield.accounts.web;

import io.github.gmshield.accounts.service.MailStandIn;
import io.github.gmshield.accounts.service.OutgoingMail;
import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import io.github.gmshield.shared.service.StartupSettings;
import io.swagger.v3.oas.annotations.Hidden;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test mode's outbox (Story 8.1): the newest mail, to one address when {@code to} is given, with the path of its
 * confirmation, recovery or email-change link when it has one. Registered only under the {@code test-mode} profile and
 * left out of both
 * OpenAPI documents; 404 when no mail matches.
 */
@Hidden
@RestController
@Profile(StartupSettings.TEST_MODE_PROFILE)
class TestModeMailController {

    static final String LATEST = "/api/v1/test-mode/mail/latest";
    private static final Pattern LINK =
            Pattern.compile("/(?:confirm-email|confirm|reset-password)\\?token=[A-Za-z0-9_-]{43}");

    private final MailStandIn outbox;

    TestModeMailController(MailStandIn outbox) {
        this.outbox = outbox;
    }

    record LatestMail(String kind, String to, String subject, String text, String link) {
    }

    @GetMapping(path = LATEST, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LatestMail> latest(@RequestParam(name = "to", required = false) String to) {
        OutgoingMail mail = outbox.latest(to).orElseThrow(() -> new ApiException(ApiProblem.forStatus(404)));
        Matcher link = LINK.matcher(mail.text());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new LatestMail(mail.kind(), mail.to(),
                mail.subject(), mail.text(), link.find() ? link.group() : null));
    }
}
