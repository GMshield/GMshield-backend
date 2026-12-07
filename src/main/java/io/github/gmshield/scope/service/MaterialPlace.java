package io.github.gmshield.scope.service;

import java.util.Objects;

/**
 * Where a material of a campaign's scope belongs, as its row in the scope says it: the campaign it belongs to, else one
 * of its game systems (the campaign's own system when the material is attached to it, else its oldest one), each named
 * as decrypted. Read only: it lets two materials of the same name be told apart. {@code toString} never prints the name.
 */
public record MaterialPlace(Kind kind, String name) {

    /** The kind of place, as the public API writes it. */
    public enum Kind {
        CAMPAIGN("campaign"),
        SYSTEM("system");

        private final String word;

        Kind(String word) {
            this.word = word;
        }

        public String word() {
            return word;
        }
    }

    public MaterialPlace {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(name, "name");
    }

    @Override
    public String toString() {
        return "MaterialPlace[kind=" + kind + "]";
    }
}
