package io.github.gmshield.scope.service;

import java.util.List;
import java.util.UUID;

/**
 * The section of its material a passage belongs to, served within a campaign's scope (internal contract 1.39.0), or
 * its chapter (1.42.0): the passage's id, then the run's passages in reading order, its own among them.
 * {@code toString} names the id and the count only.
 */
public record ScopedSection(UUID id, List<ScopedPassage> passages) {

    public ScopedSection {
        passages = List.copyOf(passages);
    }

    @Override
    public String toString() {
        return "ScopedSection[id=" + id + ", passages=" + passages.size() + "]";
    }
}
