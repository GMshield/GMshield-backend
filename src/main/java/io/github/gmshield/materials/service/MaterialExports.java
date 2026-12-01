package io.github.gmshield.materials.service;

import java.util.List;
import java.util.UUID;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Service;

/**
 * The owner's materials as the data export lists them (Story 8.6 part B), for the {@code exports} module: each with its
 * name, state, kind, format, size, where it belongs (its campaign with that campaign's system, or its systems), and
 * whether a cleaned original can be downloaded from its page ("Baixar original", part A), with that original's format
 * and size. Never a page, a passage, an extracted text or the original's bytes. Every read acts for the owner of the
 * work ({@code OwnerContext}); nothing here logs a name.
 */
@Service
@NamedInterface("service")
public class MaterialExports {

    private final Materials materials;

    MaterialExports(Materials materials) {
        this.materials = materials;
    }

    /** A system or a campaign, by id and decrypted name. */
    @NamedInterface("service")
    public record Place(UUID id, String name) {
        @Override
        public String toString() {
            return "Place[id=" + id + "]";
        }
    }

    /** The cleaned original a material serves for download: its format ({@code pdf}, {@code txt}, {@code markdown}) and size. */
    @NamedInterface("service")
    public record Original(String format, long sizeBytes) {
    }

    /**
     * One material: its id, name, state (its current version's), kind, format (its current version's, null until
     * known), size in bytes (null until known), its campaign and that campaign's system (both null when it belongs to
     * none), its systems (empty when none), and its downloadable original (null when none).
     */
    @NamedInterface("service")
    public record Entry(UUID id, String name, String state, String kind, String format, Long sizeBytes, Place campaign,
                        Place campaignSystem, List<Place> systems, Original original) {
        public Entry {
            systems = List.copyOf(systems);
        }

        @Override
        public String toString() {
            return "Entry[id=" + id + ", state=" + state + ", original=" + (original != null) + "]";
        }
    }

    /** One page of entries, and the cursor of the next (null on the last). */
    @NamedInterface("service")
    public record EntryPage(List<Entry> items, UUID nextCursor) {
        public EntryPage {
            items = List.copyOf(items);
        }
    }

    /**
     * Every material of the owner in any state, newest first, after the material {@code cursor} when it is given, at
     * most {@code limit} (1 to {@value Materials#MAX_LIMIT}).
     */
    public EntryPage page(UUID cursor, int limit) {
        Materials.ListedPage page = materials.listedWithOriginals(cursor, limit);
        return new EntryPage(page.items().stream().map(MaterialExports::entry).toList(), page.nextCursor());
    }

    private static Entry entry(Materials.Listed listed) {
        Materials.Material material = listed.material();
        Materials.Belonging belonging = material.belonging() == null ? Materials.Belonging.NOWHERE
                : material.belonging();
        Materials.CampaignPlace campaign = belonging.campaign();
        return new Entry(material.id(), material.name(), material.state(), material.kind(), listed.format(),
                material.size(), campaign == null ? null : new Place(campaign.id(), campaign.name()),
                campaign == null || campaign.system() == null ? null
                        : new Place(campaign.system().id(), campaign.system().name()),
                belonging.systems().stream().map(system -> new Place(system.id(), system.name())).toList(),
                listed.original() == null ? null
                        : new Original(listed.original().format(), listed.original().sizeBytes()));
    }
}
