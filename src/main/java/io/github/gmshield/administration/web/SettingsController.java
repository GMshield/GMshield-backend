package io.github.gmshield.administration.web;

import io.github.gmshield.accounts.service.Account;
import io.github.gmshield.limits.service.SettingProblems;
import io.github.gmshield.limits.service.Settings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The limits, thresholds and spending ceiling (Story 9.9), behind {@link AdministratorFilter}. */
@RestController
@Tag(name = "administration")
class SettingsController {

    static final String SETTINGS = AdministratorFilter.ROUTES + "/settings";
    private static final String REFUSALS = " request.not_found (404) for a caller who is not an administrator, as for an"
            + " unknown address. session.required (401) without a session, session.renewal_required (401) when the token"
            + " must be renewed first";
    private static final String NAMES = "file_size and storage (bytes), pages and questions (per month, per day),"
            + " limit_count, upload_count and rate_count, limit_window, upload_window and rate_window (seconds, whole"
            + " minutes), or spending_ceiling (US dollar cents per month; null: none)";

    private final Settings settings;

    SettingsController(Settings settings) {
        this.settings = settings;
    }

    @Schema(name = "AdministrationSetting", requiredProperties = {"name", "value", "defaultValue", "version"})
    record SettingItem(
            @Schema(description = NAMES, example = "questions") String name,
            @Schema(description = "The value in force; null for no ceiling", nullable = true, example = "60") Long value,
            @Schema(description = "The start-up value; null for no ceiling", nullable = true, example = "50")
            Long defaultValue,
            @Schema(description = "How many times it was changed; 0 while never", example = "1") long version) {
    }

    @Schema(name = "AdministrationSettings", requiredProperties = "settings")
    record SettingsView(List<SettingItem> settings) {

        static SettingsView of(List<Settings.Item> items) {
            return new SettingsView(items.stream().map(item -> new SettingItem(item.name(), item.value(),
                    item.defaultValue(), item.version())).toList());
        }
    }

    /** The shape of one change, for the document: the body is read as JSON, so that a value's own refusal is told. */
    @Schema(name = "AdministrationSettingChange", requiredProperties = {"name", "value", "version"})
    record SettingChange(
            @Schema(description = NAMES, example = "questions") String name,
            @Schema(description = "The new value, a whole number; null only for no ceiling", nullable = true,
                    example = "60") Long value,
            @Schema(description = "The version it was read at", example = "0") long version) {
    }

    @Schema(name = "AdministrationSettingsChange", requiredProperties = "settings")
    record SettingsChange(List<SettingChange> settings) {
    }

    @GetMapping(path = SETTINGS, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "readAdministrationSettings", summary = "Every limit, threshold and the spending ceiling, with"
            + " the value in force, the default and the version (contract 1.85.0), for administrators." + REFUSALS,
            parameters = @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<SettingsView> read() {
        return answer(settings.all());
    }

    @PutMapping(path = SETTINGS, consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "changeAdministrationSettings", summary = "Changes settings, all of them or none, from the next"
            + " request on, and answers the new ones (contract 1.85.0), for administrators. A value equal to the one in"
            + " force writes nothing. request.stale_version (409, params setting) when a setting has left the version"
            + " named. request.invalid (400) for no change, an unknown setting or one named twice and, with params"
            + " setting and reason, for a value: not_whole, too_small, too_large, over_storage (a file size over the"
            + " storage), under_file_size (a storage under the file size) or never_reached (rate_count over the minutes"
            + " of rate_window)." + REFUSALS,
            parameters = @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = SettingsChange.class))))
    ResponseEntity<SettingsView> change(
            @Parameter(hidden = true) @RequestAttribute(AdministratorFilter.ACTOR) Account actor,
            @RequestBody JsonNode body) {
        return answer(settings.change(actor.id(), changes(body)));
    }

    private static List<Settings.Change> changes(JsonNode body) {
        JsonNode list = body.get("settings");
        if (list == null || !list.isArray()) {
            throw SettingProblems.malformed();
        }
        List<Settings.Change> changes = new ArrayList<>();
        for (JsonNode change : list) {
            JsonNode name = change.get("name");
            JsonNode value = change.get("value");
            JsonNode version = change.get("version");
            if (name == null || !name.isString() || value == null || version == null || !version.isIntegralNumber()
                    || !version.canConvertToLong()) {
                throw SettingProblems.malformed();
            }
            changes.add(new Settings.Change(name.asString(), whole(name.asString(), value), version.longValue()));
        }
        return changes;
    }

    private static BigInteger whole(String name, JsonNode value) {
        if (value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber()) {
            throw SettingProblems.notWhole(name);
        }
        return value.bigIntegerValue();
    }

    private static ResponseEntity<SettingsView> answer(List<Settings.Item> items) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(SettingsView.of(items));
    }
}
