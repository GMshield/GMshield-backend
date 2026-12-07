package io.github.gmshield.shared.web;

import io.github.gmshield.shared.service.ContractVersions;
import io.github.gmshield.shared.service.ProblemBody;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;

/**
 * The two contract documents: {@code /v3/api-docs/public} for {@code /api/v1} and
 * {@code /v3/api-docs/internal} for {@code /internal/v1}. Each is committed under
 * {@code openapi/}, and the build fails when the generated one differs.
 */
@Configuration
public class OpenApiConfiguration {

    static final String PROBLEM_SCHEMA = ProblemBody.SCHEMA;

    /** A fixed server entry: without it the document would name the host of whoever asked. */
    @Bean
    OpenAPI baseOpenApi() {
        return new OpenAPI().servers(List.of(new Server().url("/")));
    }

    @Bean
    GroupedOpenApi publicApi() {
        return group("public", "/api/v1/**", "GMshield public API", ContractVersions.PUBLIC_API, SERVICE_CREDENTIAL,
                "The frontend's service credential (GMSHIELD_FRONTEND_CREDENTIAL); without it every"
                        + " path answers service.unauthenticated (401)");
    }

    @Bean
    GroupedOpenApi internalApi() {
        return group("internal", "/internal/v1/**", "GMshield internal API", ContractVersions.INTERNAL_API,
                WORKER_CREDENTIAL, "The worker's credential (GMSHIELD_WORKER_CREDENTIAL); without it every path"
                        + " answers service.unauthenticated (401)");
    }

    /** The frontend's service credential (Story 1.10), required on every public operation. */
    static final String SERVICE_CREDENTIAL = "serviceCredential";
    /** The worker's credential (Story 1.12), required on every internal operation. */
    static final String WORKER_CREDENTIAL = "workerCredential";

    private static GroupedOpenApi group(String name, String paths, String title, String version, String credential,
                                        String credentialDescription) {
        OpenApiCustomizer contract = api -> {
            api.info(new Info().title(title).version(version));
            api.schema(PROBLEM_SCHEMA, problemSchema());
            nullableReferences(api);
            api.getComponents().addSecuritySchemes(credential, new SecurityScheme()
                    .type(SecurityScheme.Type.HTTP).scheme("bearer").description(credentialDescription));
            api.security(List.of(new SecurityRequirement().addList(credential)));
            if (api.getPaths() != null) {
                api.getPaths().values().forEach(path -> path.readOperations().forEach(operation ->
                        operation.getResponses().addApiResponse("default", problemResponse())));
                requestRates(api);
            }
        };
        return GroupedOpenApi.builder().group(name).pathsToMatch(paths).addOpenApiCustomizer(contract).build();
    }

    /** Every counted public operation may answer 429 for the request rates (Story 9.4). */
    private static void requestRates(OpenAPI api) {
        api.getPaths().forEach((route, path) -> {
            if (!route.startsWith(COUNTED) || route.equals(NOT_COUNTED)) {
                return;
            }
            path.readOperations().forEach(operation -> {
                ApiResponse own = operation.getResponses().get(TOO_MANY);
                ApiResponse response = own == null ? problemResponse().description(REQUEST_RATE) : own;
                if (own != null) {
                    response.description(own.getDescription() + ". Or " + REQUEST_RATE);
                }
                response.addHeaderObject(HttpHeaders.RETRY_AFTER, new Header().schema(new IntegerSchema())
                        .description("Whole seconds to wait before trying again; the same as params.retryAfterSeconds"));
                operation.getResponses().addApiResponse(TOO_MANY, response);
            });
        });
    }

    private static final String COUNTED = "/api/v1/";
    /** The health path, which is not counted. */
    private static final String NOT_COUNTED = "/api/v1/version";
    private static final String TOO_MANY = "429";
    private static final String REQUEST_RATE = "limit.request_rate: too many requests from this account or this visitor's"
            + " address (contract 1.80.0). params.limit is request_rate, params.retryAfterSeconds and Retry-After say when to"
            + " try again; the answer does not say which of the two counts was passed";

    /**
     * A property that is a reference to another schema or null (Story 1.19: a page's picture) is written by the
     * annotations as {@code $ref} beside the type null, which code generators read as never null: it becomes
     * {@code anyOf} the reference and null, with its description.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void nullableReferences(OpenAPI api) {
        if (api.getComponents() == null || api.getComponents().getSchemas() == null) {
            return;
        }
        for (Schema schema : api.getComponents().getSchemas().values()) {
            Map<String, Schema> properties = schema.getProperties();
            if (properties == null) {
                continue;
            }
            properties.replaceAll((name, property) -> property.get$ref() == null || property.getTypes() == null
                    || !property.getTypes().contains("null") ? property
                    : new JsonSchema().anyOf(List.of(new JsonSchema().$ref(property.get$ref()),
                            new JsonSchema().types(Set.of("null")))).description(property.getDescription()));
        }
    }

    private static Schema<Object> problemSchema() {
        Schema<Object> problem = new ObjectSchema();
        problem.description("Every error of this API (RFC 9457 problem detail).");
        problem.addProperty("type", new StringSchema().description("urn:gmshield:problem: followed by the code"));
        problem.addProperty("title", new StringSchema());
        problem.addProperty("status", new IntegerSchema());
        problem.addProperty("category", new StringSchema());
        problem.addProperty("code", new StringSchema().description("category.reason"));
        problem.addProperty("params", new ObjectSchema().additionalProperties(true));
        problem.addProperty("traceId", new StringSchema());
        problem.required(List.of("type", "title", "status", "category", "code", "params", "traceId"));
        return problem;
    }

    private static ApiResponse problemResponse() {
        return new ApiResponse()
                .description("Any error")
                .content(new Content().addMediaType(ProblemBody.MEDIA_TYPE,
                        new MediaType().schema(new Schema<>().$ref(ProblemBody.SCHEMA_REF))));
    }
}
