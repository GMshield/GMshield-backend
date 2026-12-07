package io.github.gmshield.accounts.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Google sign-in over HTTP in test mode, through the Google stand-in, for the flow tests that need it. */
final class GoogleSignIns {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A flow test's call to the backend. */
    @FunctionalInterface
    interface Call {
        HttpResponse<String> call(String method, String path, String session, Map<String, Object> body) throws Exception;
    }

    private GoogleSignIns() {
    }

    /** A started attempt: its {@code token} and its {@code state}. */
    static Map<String, String> start(Call call) throws Exception {
        JsonNode attempt = ok(call.call("POST", SignInController.START, null, null));
        Map<String, String> started = new HashMap<>();
        started.put("token", attempt.path("attemptToken").asString());
        for (String pair : URI.create(attempt.path("authorizationUrl").asString()).getRawQuery().split("&")) {
            if (pair.startsWith("state=")) {
                started.put("state", URLDecoder.decode(pair.substring(6), StandardCharsets.UTF_8));
            }
        }
        return started;
    }

    /** Google's answer for the identity {@code sub} at {@code email}, on a new attempt. */
    static JsonNode callback(Call call, String sub, String email) throws Exception {
        return callback(call, start(call), sub, email);
    }

    /** Google's answer for the identity {@code sub} at {@code email}, on this attempt. */
    static JsonNode callback(Call call, Map<String, String> attempt, String sub, String email) throws Exception {
        return ok(call.call("POST", SignInController.CALLBACK, null, Map.of("attemptToken", attempt.get("token"),
                "state", attempt.get("state"), "code", "stand-in." + sub + "." + email)));
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
}
