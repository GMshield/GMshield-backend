package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.gmshield.HttpTestSupport;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/**
 * Outside test mode, with the switch {@code GMSHIELD_PASSWORD_SIGN_UP} unset (Story 8.1): password sign-up is closed,
 * its routes answer {@code request.sign_up_closed} (404) before reading anything, and test mode's outbox does not exist.
 */
class SignUpClosedTest extends HttpTestSupport {

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void signUpSaysItIsClosed() throws Exception {
        HttpResponse<String> response = get(SignUpController.SIGN_UP);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(json(response).path("open").asBoolean(true)).isFalse();
    }

    @Test
    void theSignUpTheResendTheConfirmationPasswordSignInAndRecoveryAnswerSignUpClosed() throws Exception {
        String signUp = "{\"username\":\"fechado_1\",\"email\":\"closed@example.test\",\"password\":\"Lanterna-Azul-77\","
                + "\"termsAccepted\":true}";
        // A language that would be refused while open still answers sign_up_closed: the switch is checked first.
        String badLanguage = "{\"username\":\"fechado_1\",\"email\":\"closed@example.test\","
                + "\"password\":\"Lanterna-Azul-77\",\"termsAccepted\":true,\"language\":\"fr\"}";
        for (String[] call : new String[][] {{SignUpController.SIGN_UP, signUp}, {SignUpController.SIGN_UP, badLanguage},
                {SignUpController.RESEND, "{\"pending\":\"" + "A".repeat(43) + "\",\"language\":\"fr\"}"},
                {SignUpController.CONFIRM, "{\"token\":\"" + "A".repeat(43) + "\",\"password\":\"Lanterna-Azul-77\"}"},
                // Password sign-in (Story 8.2) exists only while sign-up is open.
                {SignInController.PASSWORD, "{\"login\":\"closed@example.test\",\"password\":\"Lanterna-Azul-77\","
                        + "\"language\":\"fr\"}"},
                // Password recovery (Story 8.3) too.
                {PasswordRecoveryController.REQUEST, "{\"email\":\"closed@example.test\",\"language\":\"fr\"}"},
                {PasswordRecoveryController.CHECK, "{\"token\":\"" + "A".repeat(43) + "\"}"},
                {PasswordRecoveryController.RESET, "{\"token\":\"" + "A".repeat(43) + "\",\"password\":\"Lanterna-Azul-77\"}"}}) {
            HttpResponse<String> response = post(call[0], call[1]);
            assertThat(response.statusCode()).as(call[0]).isEqualTo(404);
            assertThat(json(response).path("code").asString()).isEqualTo("request.sign_up_closed");
            assertThat(response.body()).doesNotContain("closed@example.test").doesNotContain("Lanterna");
        }
    }

    @Test
    void theTestModeOutboxDoesNotExist() throws Exception {
        HttpResponse<String> response = get(TestModeMailController.LATEST);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(json(response).path("code").asString()).isEqualTo("request.not_found");
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + CREDENTIAL)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
