package io.github.gmshieldfixtures.administrators.administration.service;

import io.github.gmshieldfixtures.administrators.library.service.Library;

/** Fixture: forbidden (Story 9.1). */
public class ReadsLibrary {

    public String read(Library source) {
        return source.read();
    }
}
