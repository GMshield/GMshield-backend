package io.github.gmshieldfixtures.administrators.administration.service;

import io.github.gmshieldfixtures.administrators.limits.service.Limits;

/** Fixture: allowed (Story 9.5). */
public class ReadsLimits {

    public String read(Limits source) {
        return source.read();
    }
}
