package io.github.gmshield.library.web;

import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.TestLibraries;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Through the public API, as a user who follows the first-run guidance (Story 10.5): a system and a campaign of it named
 * as the starter library was, the campaign current. For the flow tests whose accounts had that starter library from
 * their first sign-in until Story 10.5.
 */
public final class StarterLibrary {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    /** The system and the campaign created. */
    public record Created(UUID systemId, UUID campaignId) {
    }

    private StarterLibrary() {
    }

    /**
     * Creates them for the account of {@code session} on the backend at {@code base} (its scheme, host and port), named in
     * the language of {@code tag} ({@code pt-BR} or {@code en}), with the frontend's {@code credential}.
     */
    public static Created create(URI base, String credential, String session, String tag) throws Exception {
        List<String> names = TestLibraries.STARTER_NAMES.get(Language.fromTag(tag).orElseThrow());
        JsonNode system = created(base, credential, session, "/api/v1/systems", Map.of("name", names.get(0)));
        UUID systemId = UUID.fromString(system.path("id").asString());
        JsonNode campaign = created(base, credential, session, "/api/v1/campaigns",
                Map.of("name", names.get(1), "systemId", systemId.toString()));
        return new Created(systemId, UUID.fromString(campaign.path("id").asString()));
    }

    /** {@link #create(URI, String, String, String)} in pt-BR. */
    public static Created create(URI base, String credential, String session) throws Exception {
        return create(base, credential, session, "pt-BR");
    }

    private static JsonNode created(URI base, String credential, String session, String path, Map<String, String> body)
            throws Exception {
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(base.resolve(path))
                .header("Authorization", "Bearer " + credential).header("X-Session-Token", session)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 201) {
            throw new IllegalStateException("POST " + path + " answered " + response.statusCode() + ": " + response.body());
        }
        return JSON.readTree(response.body());
    }
}
