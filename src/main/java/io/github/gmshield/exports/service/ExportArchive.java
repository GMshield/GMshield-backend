package io.github.gmshield.exports.service;

import io.github.gmshield.artifacts.service.ArtifactMarkdown;
import io.github.gmshield.artifacts.service.Artifacts;
import io.github.gmshield.conversations.service.Area;
import io.github.gmshield.conversations.service.Conversations;
import io.github.gmshield.conversations.service.TurnEvent;
import io.github.gmshield.conversations.service.TurnReference;
import io.github.gmshield.library.service.Language;
import io.github.gmshield.library.service.Library;
import io.github.gmshield.library.service.Rolls;
import io.github.gmshield.library.service.Shields;
import io.github.gmshield.materials.service.MaterialExports;
import io.github.gmshield.shared.service.OwnerContext;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The archive of an account's data export (Story 8.6 part B): one ZIP written as it is read, for the owner of the work
 * ({@link OwnerContext}), into any output stream (the export's piece stream). Every list is read a page at a time.
 * While it writes it keeps the system list and ids, nothing else: the systems and campaigns (their fields), the folder
 * of each artifact and the version numbers written there, the ids of the corrected records written, and (when the
 * account has rolls) its Shields' names. The system list and the record ids grow with the library.
 *
 * <ul>
 *   <li>{@code LEIA-ME.md} ({@code README.md} in English): what each file holds, and every material with whether its
 *       original can be downloaded from its page ("Baixar original"); the originals are not in the archive.</li>
 *   <li>{@code artifacts/<campaign>/<artifact>/v<n>.md}: each version of each artifact as Markdown, for reading, as the
 *       Markdown export of one artifact writes it; the folder names made safe and unique.</li>
 *   <li>{@code artifacts.json}: every artifact the account owns (Shield notes included; never one shared into a
 *       campaign, which is listed with its own) with every version, oldest first, its fields, content and file.</li>
 *   <li>{@code conversations.json}: every conversation with all its turns, oldest first (dismissed ones marked), each
 *       with its question, its answer's text and its references as stored, quotes from books included.</li>
 *   <li>{@code materials.json}: every material, its name, state, kind, format, size, systems and campaign, and its
 *       downloadable original (null for none). No page text, passage or index data.</li>
 *   <li>{@code rolls.json}: every stored dice roll, with its Shield, campaign and system.</li>
 *   <li>Story 8.6 part C, through {@link ExportLibraryFiles}: {@code account.json}, {@code systems.json},
 *       {@code campaigns.json} and {@code records.json}; in {@code artifacts.json} the record an artifact overrides,
 *       and in {@code conversations.json} when each saved answer was saved ({@code savedAt}).</li>
 * </ul>
 *
 * The JSON files are UTF-8, each one list (empty for none; {@code account.json} one object), with ids, dates in ISO
 * 8601 (UTC), and systems and campaigns named. Nothing here logs.
 */
@Component
class ExportArchive {

    static final String README_PT = "LEIA-ME.md";
    static final String README_EN = "README.md";
    static final String ARTIFACTS = "artifacts.json";
    static final String CONVERSATIONS = "conversations.json";
    static final String MATERIALS = "materials.json";
    static final String ROLLS = "rolls.json";
    static final String ACCOUNT = "account.json";
    static final String SYSTEMS = "systems.json";
    static final String CAMPAIGNS = "campaigns.json";
    static final String RECORDS = "records.json";
    static final String ARTIFACT_FOLDER = "artifacts/";
    /** A page of every list read. */
    static final int PAGE = 50;
    /** A folder name's most code points. */
    static final int NAME_MAX = 60;
    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern UNSAFE = Pattern.compile("[\\\\/:*?\"<>|\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Set<String> RESERVED = Set.of("con", "prn", "aux", "nul", "conin$", "conout$", "com0",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9", "com\u00B9", "com\u00B2",
            "com\u00B3", "lpt0", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9", "lpt\u00B9",
            "lpt\u00B2", "lpt\u00B3");
    private static final String MARKDOWN_SPECIAL = "\\`*_[]<>&|~#!";

    private final Library library;
    private final Shields shields;
    private final Rolls rolls;
    private final Artifacts artifacts;
    private final ArtifactMarkdown markdown;
    private final Conversations conversations;
    private final MaterialExports materials;
    private final ExportLibraryFiles libraryFiles;

    ExportArchive(Library library, Shields shields, Rolls rolls, Artifacts artifacts, ArtifactMarkdown markdown,
                  Conversations conversations, MaterialExports materials, ExportLibraryFiles libraryFiles) {
        this.library = library;
        this.shields = shields;
        this.rolls = rolls;
        this.artifacts = artifacts;
        this.markdown = markdown;
        this.conversations = conversations;
        this.materials = materials;
        this.libraryFiles = libraryFiles;
    }

    /** What an archive holds, counted as it is written (for the log: counts only). */
    static final class Counts {
        long artifacts;
        long versions;
        long conversations;
        long turns;
        long materials;
        long rolls;
        long systems;
        long campaigns;
        long records;

        @Override
        public String toString() {
            return "Counts[artifacts=" + artifacts + ", versions=" + versions + ", conversations=" + conversations
                    + ", turns=" + turns + ", materials=" + materials + ", rolls=" + rolls + ", systems=" + systems
                    + ", campaigns=" + campaigns + ", records=" + records + "]";
        }
    }

    /**
     * A campaign of the account with its system: ids and names, whether it is archived, and (Story 8.6 part C) its
     * party size and level (each null while not set).
     */
    record CampaignRef(UUID id, String name, boolean archived, UUID systemId, String systemName, Integer partySize,
                       Integer partyLevel) {
    }

    /** The account's systems (with their name, edition and description) and campaigns, as the archive reads them. */
    record Places(List<Library.GameSystem> systems, List<CampaignRef> campaigns) {
    }

    /** Where an artifact's versions went: its folder, and the version numbers written there. */
    private record Folder(String path, Set<Integer> numbers) {
    }

    /** A Shield of the account: its name (null for a campaign's unnamed first one) and its campaign. */
    private record ShieldRef(UUID id, String name, CampaignRef campaign) {
    }

    /**
     * Writes the whole archive for the owner of the work into {@code out}, in {@code language} (the README and the
     * names of core record types), as at {@code at}; closes nothing. A read that fails throws.
     */
    Counts write(OutputStream out, Language language, Instant at) {
        OwnerContext.require();
        Counts counts = new Counts();
        try {
            ZipOutputStream zip = new ZipOutputStream(new KeptOpen(out), StandardCharsets.UTF_8);
            Places places = places();
            List<CampaignRef> campaigns = places.campaigns();
            entry(zip, language == Language.EN ? README_EN : README_PT);
            readme(zip, language, at);
            zip.closeEntry();
            entry(zip, ACCOUNT);
            libraryFiles.accountJson(zip);
            zip.closeEntry();
            Map<UUID, Folder> folders = markdownFiles(zip, campaigns, language, counts);
            entry(zip, ARTIFACTS);
            artifactsJson(zip, campaigns, folders, language);
            zip.closeEntry();
            entry(zip, CONVERSATIONS);
            conversationsJson(zip, campaigns, counts);
            zip.closeEntry();
            entry(zip, MATERIALS);
            materialsJson(zip, counts);
            zip.closeEntry();
            entry(zip, ROLLS);
            rollsJson(zip, campaigns, counts);
            zip.closeEntry();
            entry(zip, SYSTEMS);
            counts.systems = libraryFiles.systemsJson(zip, places.systems());
            zip.closeEntry();
            entry(zip, CAMPAIGNS);
            counts.campaigns = libraryFiles.campaignsJson(zip, campaigns);
            zip.closeEntry();
            entry(zip, RECORDS);
            counts.records = libraryFiles.recordsJson(zip, places.systems(), language);
            zip.closeEntry();
            // Finishes the archive and frees its deflater; the caller's stream stays open (KeptOpen).
            zip.close();
        } catch (IOException e) {
            throw new UncheckedIOException("export archive not written", e);
        }
        return counts;
    }

    // --- campaigns

    /** Every system of the account, and every campaign, archived ones included, system by system. */
    private Places places() {
        List<Library.GameSystem> systemsFound = new ArrayList<>();
        List<CampaignRef> found = new ArrayList<>();
        UUID systemCursor = null;
        do {
            Library.SystemPage systems = library.systems(systemCursor, PAGE);
            for (Library.GameSystem system : systems.items()) {
                systemsFound.add(system);
                for (boolean archived : new boolean[] {false, true}) {
                    UUID cursor = null;
                    do {
                        Optional<Library.CampaignPage> page = library.campaigns(system.id(), archived, cursor, PAGE);
                        if (page.isEmpty()) {
                            break;
                        }
                        page.get().items().forEach(campaign -> found.add(new CampaignRef(campaign.id(),
                                campaign.name(), campaign.archived(), system.id(), system.name(),
                                campaign.partySize(), campaign.partyLevel())));
                        cursor = page.get().nextCursor();
                    } while (cursor != null);
                }
            }
            systemCursor = systems.nextCursor();
        } while (systemCursor != null);
        return new Places(systemsFound, found);
    }

    // --- artifacts

    /**
     * Each version of each of the account's own artifacts as {@code artifacts/<campaign>/<artifact>/v<n>.md}; answers
     * where each artifact's versions went.
     */
    private Map<UUID, Folder> markdownFiles(ZipOutputStream zip, List<CampaignRef> campaigns, Language language,
                                           Counts counts) throws IOException {
        Map<UUID, Folder> folders = new LinkedHashMap<>();
        Set<String> campaignFolders = new HashSet<>();
        for (CampaignRef campaign : campaigns) {
            String campaignFolder = unique(campaignFolders, safe(campaign.name(), language == Language.EN
                    ? "campaign" : "campanha"));
            Set<String> artifactFolders = new HashSet<>();
            Map<String, String> types = null;
            for (Artifacts.Summary summary : ownArtifacts(campaign.id())) {
                if (types == null) {
                    types = markdown.typeNames(campaign.id(), language);
                }
                String folder = ARTIFACT_FOLDER + campaignFolder + "/" + unique(artifactFolders,
                        safe(summary.name(), language == Language.EN ? "artifact" : "artefato"));
                Set<Integer> written = new TreeSet<>();
                for (Artifacts.VersionSummary version : versions(campaign.id(), summary.id())) {
                    Optional<Artifacts.Artifact> read = artifacts.get(campaign.id(), summary.id(), version.number());
                    if (read.isEmpty()) {
                        continue;
                    }
                    entry(zip, folder + "/v" + version.number() + ".md");
                    zip.write(ArtifactMarkdown.markdown(read.get(), types, language)
                            .getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                    written.add(version.number());
                    counts.versions++;
                }
                folders.put(summary.id(), new Folder(folder, written));
                counts.artifacts++;
            }
        }
        return folders;
    }

    /** {@code artifacts.json}: every artifact the account owns, each with every version, oldest first. */
    private void artifactsJson(OutputStream out, List<CampaignRef> campaigns, Map<UUID, Folder> folders,
                               Language language) throws IOException {
        JsonList list = new JsonList(out);
        for (CampaignRef campaign : campaigns) {
            Map<String, String> types = null;
            Map<UUID, String> shieldNames = null;
            List<Artifacts.Summary> own = ownArtifacts(campaign.id());
            Map<UUID, Map<String, Object>> overrides = libraryFiles.overrides(campaign.id(),
                    own.stream().map(Artifacts.Summary::id).toList());
            for (Artifacts.Summary summary : own) {
                if (types == null) {
                    types = markdown.typeNames(campaign.id(), language);
                }
                Optional<Artifacts.Artifact> newest = artifacts.get(campaign.id(), summary.id());
                if (newest.isEmpty()) {
                    continue;
                }
                Folder folder = folders.get(summary.id());
                List<Map<String, Object>> versions = new ArrayList<>();
                for (Artifacts.VersionSummary version : versions(campaign.id(), summary.id())) {
                    Optional<Artifacts.Artifact> read = version.number() == newest.get().version() ? newest
                            : artifacts.get(campaign.id(), summary.id(), version.number());
                    if (read.isEmpty()) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("number", version.number());
                    item.put("recordType", read.get().recordType());
                    item.put("recordTypeName", types.getOrDefault(read.get().recordType(), read.get().recordType()));
                    item.put("name", read.get().name());
                    item.put("fields", read.get().fields().stream().map(field -> field(field.name(), field.value()))
                            .toList());
                    item.put("content", read.get().content());
                    item.put("createdAt", iso(version.createdAt()));
                    item.put("file", folder != null && folder.numbers().contains(version.number())
                            ? folder.path() + "/v" + version.number() + ".md" : null);
                    versions.add(item);
                }
                Artifacts.Artifact artifact = newest.get();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", artifact.id().toString());
                item.put("name", artifact.name());
                item.put("recordType", artifact.recordType());
                item.put("recordTypeName", types.getOrDefault(artifact.recordType(), artifact.recordType()));
                item.put("campaign", campaign(campaign));
                item.put("system", place(campaign.systemId(), campaign.systemName()));
                if (artifact.shieldId() != null) {
                    if (shieldNames == null) {
                        shieldNames = shieldNames(campaign);
                    }
                    item.put("shield", place(artifact.shieldId(), shieldNames.get(artifact.shieldId())));
                } else {
                    item.put("shield", null);
                }
                item.put("conversationId", artifact.conversationId() == null ? null
                        : artifact.conversationId().toString());
                item.put("createdAt", iso(artifact.createdAt()));
                item.put("currentVersion", artifact.currentVersion());
                item.put("references", artifact.references().stream().map(ExportArchive::reference).toList());
                item.put("overrides", overrides.get(artifact.id()));
                item.put("versions", versions);
                list.add(item);
            }
        }
        list.end();
    }

    /** The campaign's own artifacts (notes included), newest first, a page at a time; none shared into it. */
    private List<Artifacts.Summary> ownArtifacts(UUID campaignId) {
        List<Artifacts.Summary> own = new ArrayList<>();
        UUID cursor = null;
        do {
            Optional<Artifacts.Page> page = artifacts.list(campaignId, null, cursor, 0, PAGE);
            if (page.isEmpty()) {
                break;
            }
            page.get().items().stream().filter(summary -> summary.sharedFrom() == null).forEach(own::add);
            cursor = page.get().nextCursor();
        } while (cursor != null);
        return own;
    }

    /** Every version of the artifact, oldest first. */
    private List<Artifacts.VersionSummary> versions(UUID campaignId, UUID artifactId) {
        List<Artifacts.VersionSummary> found = new ArrayList<>();
        Integer cursor = null;
        do {
            Optional<Artifacts.VersionPage> page = artifacts.versions(campaignId, artifactId, cursor, 0, PAGE);
            if (page.isEmpty()) {
                break;
            }
            found.addAll(page.get().items());
            cursor = page.get().nextCursor();
        } while (cursor != null);
        return found.reversed();
    }

    // --- conversations

    /** {@code conversations.json}: every conversation of every campaign, with all its turns, oldest first. */
    private void conversationsJson(OutputStream out, List<CampaignRef> campaigns, Counts counts) throws IOException {
        JsonList list = new JsonList(out);
        for (CampaignRef campaign : campaigns) {
            for (Area area : Area.values()) {
                // The list is paged by offset in the order of the newest question: collect it first (each id once),
                // then read each conversation by id, so a question asked meanwhile moves nothing being written.
                Map<UUID, Conversations.Summary> found = new LinkedHashMap<>();
                Integer offset = 0;
                while (offset != null) {
                    Optional<Conversations.Page> page = conversations.list(campaign.id(), area, offset, PAGE);
                    if (page.isEmpty()) {
                        break;
                    }
                    page.get().items().forEach(summary -> found.putIfAbsent(summary.id(), summary));
                    offset = page.get().nextOffset();
                }
                for (Conversations.Summary summary : found.values()) {
                    if (conversation(list, campaign, summary, counts)) {
                        counts.conversations++;
                    }
                }
            }
        }
        list.end();
    }

    /** One conversation: its fields, then its turns a page at a time. False when it went meanwhile. */
    private boolean conversation(JsonList list, CampaignRef campaign, Conversations.Summary summary, Counts counts)
            throws IOException {
        // Read by id: one deleted since the list was read is left out.
        Optional<Conversations.Opened> opened = conversations.conversation(summary.id());
        Optional<List<Conversations.HistoryTurn>> first = opened.isEmpty() ? Optional.empty()
                : conversations.turnPage(summary.id(), 0, PAGE);
        if (opened.isEmpty() || first.isEmpty()) {
            return false;
        }
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("id", summary.id().toString());
        head.put("name", opened.get().name());
        head.put("area", summary.area().word());
        head.put("campaign", campaign(campaign));
        head.put("system", place(campaign.systemId(), campaign.systemName()));
        head.put("createdAt", iso(summary.createdAt()));
        head.put("lastAskedAt", iso(summary.lastAskedAt()));
        String headText = JSON.writeValueAsString(head);
        list.open(headText.substring(0, headText.length() - 1) + ",\"turns\":[");
        boolean any = false;
        int offset = 0;
        List<Conversations.HistoryTurn> page = first.get();
        while (true) {
            for (Conversations.HistoryTurn turn : page) {
                list.raw((any ? ",\n" : "\n") + JSON.writeValueAsString(turn(turn)));
                any = true;
                counts.turns++;
            }
            if (page.size() < PAGE) {
                break;
            }
            offset += page.size();
            page = conversations.turnPage(summary.id(), offset, PAGE).orElse(List.of());
        }
        list.raw(any ? "\n]}" : "]}");
        return true;
    }

    /**
     * A turn as exported: its kind, question, language, time, whether its answer is a saved answer ({@code bookmarked})
     * and when it was saved ({@code savedAt}), whether it was dismissed, its answer's text (the stored text pieces
     * together; null when none), whether it was stopped, its error code (null for none), its proposal and its references
     * as the stream sends them.
     */
    private static Map<String, Object> turn(Conversations.HistoryTurn history) {
        Conversations.StoredTurn turn = history.turn();
        StringBuilder answer = new StringBuilder();
        boolean answered = false;
        boolean stopped = false;
        String error = null;
        JsonNode references = null;
        JsonNode proposal = null;
        for (Conversations.StoredEvent event : turn.events()) {
            switch (event.type()) {
                case TurnEvent.DELTA -> {
                    answer.append(event.data().path("text").asString(""));
                    answered = true;
                }
                case TurnEvent.ERROR -> error = event.data().path("code").asString(null);
                case TurnEvent.DONE -> {
                    stopped = event.data().path("stopped").asBoolean(false);
                    references = event.data().get("references");
                    proposal = event.data().get("proposal");
                }
                default -> {
                    // citations and tiers are placed in the answer's text; its references hold what they cite
                }
            }
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", turn.id().toString());
        item.put("kind", turn.kind().word());
        item.put("question", turn.question());
        item.put("language", turn.language());
        item.put("askedAt", iso(turn.createdAt()));
        item.put("bookmarked", turn.bookmarked());
        item.put("savedAt", iso(history.savedAt()));
        item.put("dismissed", history.dismissed());
        item.put("answer", answered ? answer.toString() : null);
        item.put("stopped", stopped);
        item.put("error", error);
        item.put("proposal", proposal == null || proposal.isNull() ? null : proposal);
        item.put("references", references == null || !references.isArray() ? List.of() : references);
        return item;
    }

    // --- materials

    /** {@code materials.json}: every material, newest first. */
    private void materialsJson(OutputStream out, Counts counts) throws IOException {
        JsonList list = new JsonList(out);
        UUID cursor = null;
        do {
            MaterialExports.EntryPage page = materials.page(cursor, PAGE);
            for (MaterialExports.Entry entry : page.items()) {
                list.add(material(entry));
                counts.materials++;
            }
            cursor = page.nextCursor();
        } while (cursor != null);
        list.end();
    }

    private static Map<String, Object> material(MaterialExports.Entry entry) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", entry.id().toString());
        item.put("name", entry.name());
        item.put("state", entry.state());
        item.put("kind", entry.kind());
        item.put("format", entry.format());
        item.put("sizeBytes", entry.sizeBytes());
        item.put("campaign", entry.campaign() == null ? null : place(entry.campaign().id(), entry.campaign().name()));
        item.put("system", entry.campaignSystem() == null ? null
                : place(entry.campaignSystem().id(), entry.campaignSystem().name()));
        item.put("systems", entry.systems().stream().map(system -> place(system.id(), system.name())).toList());
        item.put("originalDownloadable", entry.original() != null);
        if (entry.original() == null) {
            item.put("original", null);
        } else {
            Map<String, Object> original = new LinkedHashMap<>();
            original.put("format", entry.original().format());
            original.put("sizeBytes", entry.original().sizeBytes());
            item.put("original", original);
        }
        return item;
    }

    // --- rolls

    /** {@code rolls.json}: every stored roll of a live Shield, oldest stored first. */
    private void rollsJson(OutputStream out, List<CampaignRef> campaigns, Counts counts) throws IOException {
        JsonList list = new JsonList(out);
        Map<UUID, ShieldRef> shieldsById = null;
        UUID cursor = null;
        do {
            Rolls.OwnerRollPage page = rolls.everyRoll(cursor, PAGE);
            if (!page.items().isEmpty() && shieldsById == null) {
                // Only an account with rolls reads its Shields.
                shieldsById = shieldsOf(campaigns);
            }
            for (Rolls.ShieldRoll found : page.items()) {
                ShieldRef shield = shieldsById == null ? null : shieldsById.get(found.shieldId());
                if (shield == null) {
                    continue;
                }
                Rolls.Roll roll = found.roll();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", roll.id().toString());
                item.put("formula", roll.formula());
                item.put("results", roll.results());
                item.put("total", roll.total());
                item.put("label", roll.label());
                item.put("rolledAt", iso(roll.rolledAt()));
                item.put("shield", place(shield.id(), shield.name()));
                item.put("campaign", campaign(shield.campaign()));
                item.put("system", place(shield.campaign().systemId(), shield.campaign().systemName()));
                list.add(item);
                counts.rolls++;
            }
            cursor = page.nextCursor();
        } while (cursor != null);
        list.end();
    }

    private Map<UUID, ShieldRef> shieldsOf(List<CampaignRef> campaigns) {
        Map<UUID, ShieldRef> found = new HashMap<>();
        for (CampaignRef campaign : campaigns) {
            shieldNames(campaign).forEach((id, name) -> found.put(id, new ShieldRef(id, name, campaign)));
        }
        return found;
    }

    /** The campaign's live Shields' names by id (null for its unnamed first one). */
    private Map<UUID, String> shieldNames(CampaignRef campaign) {
        Map<UUID, String> names = new HashMap<>();
        UUID cursor = null;
        do {
            Optional<Shields.ShieldPage> page = shields.existingShields(campaign.id(), cursor, PAGE);
            if (page.isEmpty()) {
                break;
            }
            page.get().items().forEach(shield -> names.put(shield.id(), shield.name()));
            cursor = page.get().nextCursor();
        } while (cursor != null);
        return names;
    }

    // --- the README

    private void readme(OutputStream out, Language language, Instant at) throws IOException {
        boolean en = language == Language.EN;
        StringBuilder text = new StringBuilder();
        if (en) {
            text.append("# Your GMshield data\n\n")
                    .append("Exported on ").append(iso(at)).append(" (UTC). Every text file is UTF-8; every date is"
                            + " ISO 8601 in UTC. Each JSON file but `account.json` (one object) holds one list, empty"
                            + " when there is nothing of its kind; every item has its id, and systems and campaigns"
                            + " are named.\n\n")
                    .append("## Files\n\n")
                    .append("- `account.json`: your account: username, email address, sign-in methods (`password`,"
                            + " `google`), tier, and the language and theme you chose (null until chosen). No password"
                            + " or other credential.\n")
                    .append("- `systems.json`: every system you made, with its name, edition and description, the"
                            + " record types you approved from a proposal (name, key and the material it came from; not"
                            + " the built-in types) and its terms (name, definition, aliases and the material it came"
                            + " from).\n")
                    .append("- `campaigns.json`: every campaign, archived ones included, with its system, whether it is"
                            + " archived, party size and level, and its scope settings: which tiers are on, whether the"
                            + " model may answer from its own knowledge, and which materials are switched off.\n")
                    .append("- `records.json`: every record read from your books that you corrected, as corrected:"
                            + " its system, type, name and fields, the type it was first read as, when it was"
                            + " corrected, and where it was read from.\n")
                    .append("- `artifacts.json`: every artifact you own (Shield notes included), with its campaign,"
                            + " system, Shield, record type, references, the record it overrides (null for none) and"
                            + " every version, oldest first: its name, fields, content, date and its Markdown file."
                            + " Artifacts shared into a campaign are listed once, with their own campaign.\n")
                    .append("- `artifacts/<campaign>/<artifact>/v<n>.md`: each version of each artifact as Markdown,"
                            + " for reading.\n")
                    .append("- `conversations.json`: every conversation, with its campaign, system, area (`questions`,"
                            + " `rules`, `stories`, `character-creation`, `monsters` or `encounters`) and all its turns,"
                            + " oldest first: the question, the answer's"
                            + " text, its references as they were stored (quotes from your books included), whether its answer"
                            + " is a saved answer (`bookmarked`) and when it was saved (`savedAt`, null when it is not"
                            + " a saved answer), and whether the turn was dismissed.\n")
                    .append("- `materials.json`: the list of your materials: name, state, kind, format, size in"
                            + " bytes, systems and campaign, and whether an original can be downloaded.\n")
                    .append("- `rolls.json`: every stored dice roll: formula, results, total, label, date, and its"
                            + " Shield, campaign and system.\n\n")
                    .append("## What is not in this archive\n\n")
                    .append("Your sessions; your sign-in history; the security log; your acceptance of the terms of"
                            + " use; ontology proposals still waiting for your decision; the results of rule and"
                            + " balance checks; your search history; the text extracted from your books' pages and"
                            + " their passages; the records read from your books that you did not correct; and the"
                            + " originals of your materials (below).\n\n")
                    .append("## Originals of your materials\n\n")
                    .append("The original files are not in this archive. Download each one from its material's page"
                            + " in \"My Files\" with \"Download original\" (the \"Export data\" card of your Account"
                            + " page lists them too).\n\n");
        } else {
            text.append("# Seus dados do GMshield\n\n")
                    .append("Exportado em ").append(iso(at)).append(" (UTC). Todo arquivo de texto é UTF-8; toda data"
                            + " está em ISO 8601, em UTC. Cada arquivo JSON, menos o `account.json` (um objeto), tem"
                            + " uma lista, vazia quando não há nada daquele tipo; todo item tem seu id, e sistemas e"
                            + " campanhas vêm com o nome.\n\n")
                    .append("## Arquivos\n\n")
                    .append("- `account.json`: a sua conta: nome de usuário, endereço de email, formas de entrar"
                            + " (`password` para senha, `google`), plano, e o idioma e o tema que você escolheu (null"
                            + " até escolher). Nenhuma senha ou outra credencial.\n")
                    .append("- `systems.json`: todos os sistemas que você criou, com nome, edição e descrição, os tipos"
                            + " de registro que você aprovou de uma proposta (nome, chave e o material de onde vieram;"
                            + " não os tipos básicos) e os termos (nome, definição, sinônimos e o material de onde"
                            + " vieram).\n")
                    .append("- `campaigns.json`: todas as campanhas, arquivadas incluídas, com o sistema, se está"
                            + " arquivada, o tamanho e o nível do grupo, e as configurações de escopo: quais camadas"
                            + " estão ligadas, se o modelo pode responder com o próprio conhecimento e quais materiais"
                            + " estão desligados.\n")
                    .append("- `records.json`: todos os registros lidos dos seus livros que você corrigiu, como"
                            + " corrigidos: sistema, tipo, nome e campos, o tipo com que foram lidos primeiro, quando"
                            + " foram corrigidos e de onde foram lidos.\n")
                    .append("- `artifacts.json`: todos os artefatos que são seus (notas de Escudo incluídas), com a"
                            + " campanha, o sistema, o Escudo, o tipo de registro, as referências, o registro que ele"
                            + " substitui (null quando nenhum) e todas as versões,"
                            + " da mais antiga à mais nova: nome, campos, conteúdo, data e o arquivo Markdown."
                            + " Artefatos compartilhados com uma campanha aparecem uma vez só, com a campanha de"
                            + " origem.\n")
                    .append("- `artifacts/<campanha>/<artefato>/v<n>.md`: cada versão de cada artefato em Markdown,"
                            + " para leitura.\n")
                    .append("- `conversations.json`: todas as conversas, com a campanha, o sistema, a área"
                            + " (`questions` para Consultas, `rules` para Criação de Regras, `stories` para"
                            + " Criação de Histórias, `character-creation` para Criação de Personagens, `monsters` para"
                            + " Criação de Monstros, `encounters` para Criação de Encontros) e todas as perguntas, da mais antiga à mais nova: a pergunta, o texto da resposta, as referências como foram"
                            + " guardadas (citações dos seus livros incluídas), se a resposta é uma resposta salva"
                            + " (`bookmarked`) e quando foi salva (`savedAt`, null quando não é uma resposta salva), e"
                            + " se a pergunta foi dispensada.\n")
                    .append("- `materials.json`: a lista dos seus materiais: nome, estado, tipo, formato, tamanho em"
                            + " bytes, sistemas e campanha, e se há um original para baixar.\n")
                    .append("- `rolls.json`: todas as rolagens de dados guardadas: fórmula, resultados, total,"
                            + " rótulo, data, e o Escudo, a campanha e o sistema.\n\n")
                    .append("## O que não está neste arquivo\n\n")
                    .append("As suas sessões; o seu histórico de entradas; o registro de segurança; o seu aceite dos"
                            + " termos de uso; propostas de ontologia ainda esperando a sua decisão; os resultados das"
                            + " verificações de regras e de equilíbrio; o seu histórico de buscas; o texto extraído"
                            + " das páginas dos seus livros e os seus trechos; os registros lidos dos seus livros que"
                            + " você não corrigiu; e os originais dos seus materiais (abaixo).\n\n")
                    .append("## Originais dos seus materiais\n\n")
                    .append("Os arquivos originais não estão neste arquivo. Baixe cada um na página do material, em"
                            + " \"Meus Arquivos\", com \"Baixar original\" (o cartão \"Exportar dados\" da página Conta"
                            + " também os lista).\n\n");
        }
        out.write(text.toString().getBytes(StandardCharsets.UTF_8));
        boolean any = false;
        UUID cursor = null;
        do {
            MaterialExports.EntryPage page = materials.page(cursor, PAGE);
            for (MaterialExports.Entry entry : page.items()) {
                String line = "- " + markdownText(entry.name()) + ": " + (entry.original() == null
                        ? (en ? "no original to download" : "sem original para baixar")
                        : (en ? "original available (" : "original disponível (")
                                + entry.original().format().toUpperCase(Locale.ROOT) + ", "
                                + entry.original().sizeBytes() + " bytes)") + "\n";
                out.write(line.getBytes(StandardCharsets.UTF_8));
                any = true;
            }
            cursor = page.nextCursor();
        } while (cursor != null);
        if (!any) {
            out.write((en ? "You have no materials.\n" : "Você não tem materiais.\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    // --- names and values

    /**
     * A name as one folder of a path: NFC, spaces (tabs and line ends too) collapsed into one, the characters no file
     * system takes (and controls) as {@code _}, no leading or trailing dot or space, at most {@value #NAME_MAX} code
     * points, a device name of Windows prefixed with {@code _}; {@code fallback} when nothing is left.
     */
    static String safe(String name, String fallback) {
        String text = name == null ? "" : Normalizer.normalize(name, Normalizer.Form.NFC);
        text = UNSAFE.matcher(SPACES.matcher(text).replaceAll(" ")).replaceAll("_").strip();
        if (text.codePointCount(0, text.length()) > NAME_MAX) {
            text = text.substring(0, text.offsetByCodePoints(0, NAME_MAX));
        }
        text = trimDotsAndSpaces(text);
        if (text.isEmpty()) {
            return fallback;
        }
        String base = text.contains(".") ? text.substring(0, text.indexOf('.')) : text;
        return RESERVED.contains(base.toLowerCase(Locale.ROOT)) ? "_" + text : text;
    }

    /** {@code text} without leading and trailing dots and spaces; a linear scan, not a regular expression (S8786). */
    static String trimDotsAndSpaces(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && (text.charAt(start) == '.' || text.charAt(start) == ' ')) {
            start++;
        }
        while (end > start && (text.charAt(end - 1) == '.' || text.charAt(end - 1) == ' ')) {
            end--;
        }
        return text.substring(start, end);
    }

    /**
     * {@code name}, or {@code name (2)}, {@code name (3)}... the first not yet in {@code taken} (ignoring case); the
     * name is cut first so that with its number it stays within {@value #NAME_MAX} code points.
     */
    static String unique(Set<String> taken, String name) {
        String candidate = name;
        int number = 2;
        while (!taken.add(candidate.toLowerCase(Locale.ROOT))) {
            String suffix = " (" + number++ + ")";
            int room = NAME_MAX - suffix.length();
            String base = name.codePointCount(0, name.length()) > room
                    ? name.substring(0, name.offsetByCodePoints(0, room)).stripTrailing() : name;
            candidate = base + suffix;
        }
        return candidate;
    }

    /** A text shown as itself in Markdown: on one line, every character that would make markup escaped. */
    static String markdownText(String text) {
        String line = text == null ? "" : text.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ');
        StringBuilder out = new StringBuilder(line.length() + 8);
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (MARKDOWN_SPECIAL.indexOf(c) >= 0) {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    static Map<String, Object> campaign(CampaignRef campaign) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", campaign.id().toString());
        item.put("name", campaign.name());
        item.put("archived", campaign.archived());
        return item;
    }

    static Map<String, Object> place(UUID id, String name) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id.toString());
        item.put("name", name);
        return item;
    }

    static Map<String, Object> field(String name, String value) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("value", value);
        return item;
    }

    /** An artifact's reference, as stored with it. */
    private static Map<String, Object> reference(TurnReference reference) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("number", reference.number());
        item.put("kind", reference.kind());
        item.put("materialName", reference.materialName());
        item.put("sectionPath", reference.sectionPath());
        item.put("page", reference.page());
        item.put("removed", reference.removed());
        item.put("tier", reference.tier());
        TurnReference.Cited cited = reference.record();
        if (cited == null) {
            item.put("record", null);
        } else {
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("id", cited.id().toString());
            record.put("type", cited.type());
            record.put("name", cited.name());
            record.put("fields", cited.fields().stream().map(field -> field(field.name(), field.value())).toList());
            record.put("artifactVersion", cited.artifactVersion());
            item.put("record", record);
        }
        return item;
    }

    static String iso(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static void entry(ZipOutputStream zip, String name) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
    }

    /** One JSON list written item by item: {@code [}, the items one per line, {@code ]}. */
    static final class JsonList {
        private final OutputStream out;
        private boolean first = true;

        JsonList(OutputStream out) throws IOException {
            this.out = out;
            out.write('[');
        }

        void add(Object item) throws IOException {
            out.write((first ? "\n" : ",\n").getBytes(StandardCharsets.UTF_8));
            out.write(JSON.writeValueAsBytes(item));
            first = false;
        }

        /** Starts an item whose rest {@link #raw} writes. */
        void open(String start) throws IOException {
            out.write((first ? "\n" : ",\n").getBytes(StandardCharsets.UTF_8));
            out.write(start.getBytes(StandardCharsets.UTF_8));
            first = false;
        }

        void raw(String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }

        void end() throws IOException {
            out.write((first ? "]\n" : "\n]\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The caller's stream, which closing the ZIP leaves open. */
    private static final class KeptOpen extends java.io.FilterOutputStream {
        KeptOpen(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }
}
