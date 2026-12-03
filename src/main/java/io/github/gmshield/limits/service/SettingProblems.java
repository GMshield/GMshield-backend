package io.github.gmshield.limits.service;

import io.github.gmshield.shared.service.ApiException;
import io.github.gmshield.shared.service.ApiProblem;
import java.util.Map;

/** Why a change of settings is refused (Story 9.9). Params: {@code setting} and, for an invalid value, {@code reason}. */
public final class SettingProblems {

    /** Not a whole number; for a window, also not whole minutes. */
    static final String NOT_WHOLE = "not_whole";
    static final String TOO_SMALL = "too_small";
    static final String TOO_LARGE = "too_large";
    /** A file size over the storage. */
    static final String OVER_STORAGE = "over_storage";
    /** A storage under the file size. */
    static final String UNDER_FILE_SIZE = "under_file_size";
    /** More minutes than the window of {@code rate} has. */
    static final String NEVER_REACHED = "never_reached";

    private SettingProblems() {
    }

    /** A request that is no list of changes: empty, a setting twice, an unknown one, a part that is missing. */
    public static ApiException malformed() {
        return new ApiException(ApiProblem.forStatus(400));
    }

    /** A value that is no whole number; an unknown setting is malformed. */
    public static ApiException notWhole(String name) {
        return Setting.of(name).map(setting -> invalid(setting, NOT_WHOLE)).orElseGet(SettingProblems::malformed);
    }

    static ApiException invalid(Setting setting, String reason) {
        return new ApiException(ApiProblem.forStatus(400)
                .withParams(Map.of("setting", setting.code(), "reason", reason)));
    }

    static ApiException stale(Setting setting) {
        return new ApiException(ApiProblem.of(409, ApiProblem.CATEGORY_REQUEST, "stale_version", "Stale version")
                .withParams(Map.of("setting", setting.code())));
    }
}
