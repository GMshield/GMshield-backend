package io.github.gmshield.conversations.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * How a batch's events are stored (Story 2.4): one JSON array, encrypted as a whole, of {@code {"type": "delta",
 * "text"}}, {@code {"type": "citation", "passageId", "offset"}} (or, Story 4.3 part C, {@code "recordId"} in place of
 * {@code "passageId"}), {@code {"type": "tier", "tier", "offset"}} (Story
 * 3.7; from contract 1.98.0 the tier may be {@code own}, the GM's own content), {@code {"type": "done"}} (with
 * {@code "stopped": true} when the GM stopped the answer, Story 2.6) and
 * {@code {"type": "error", "code"}}, in order. Their sequences are the batch row's, so they are not stored here.
 */
final class TurnEvents {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private TurnEvents() {
    }

    static byte[] encode(List<TurnEvent> events) {
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        for (TurnEvent event : events) {
            array.add(data(event).put("type", event.type()));
        }
        return JSON.writeValueAsBytes(array);
    }

    /** The events of a stored batch whose first event takes {@code firstSequence}. */
    static List<TurnEvent> decode(byte[] json, long firstSequence) {
        List<TurnEvent> events = new ArrayList<>();
        long sequence = firstSequence;
        for (JsonNode node : JSON.readTree(json)) {
            String passage = node.path("passageId").asString(null);
            String record = node.path("recordId").asString(null);
            events.add(new TurnEvent(sequence++, node.path("type").asString(), node.path("text").asString(null),
                    passage == null ? null : UUID.fromString(passage), record == null ? null : UUID.fromString(record),
                    node.has("offset") ? node.path("offset").asInt() : null, node.path("code").asString(null),
                    node.path("stopped").asBoolean(false), node.path("tier").asString(null)));
        }
        return List.copyOf(events);
    }

    /**
     * The event's data as stored: {@code {text}}, {@code {passageId, offset}} or {@code {recordId, offset}},
     * {@code {tier, offset}}, {@code {}} (or {@code {stopped: true}}) or {@code {code}}. The stream sends a
     * {@code done} event's data from {@link #doneData} instead.
     */
    static ObjectNode data(TurnEvent event) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        switch (event.type()) {
            case TurnEvent.DELTA -> data.put("text", event.text());
            case TurnEvent.CITATION -> (event.recordId() != null ? data.put("recordId", event.recordId().toString())
                    : data.put("passageId", event.passageId().toString())).put("offset", event.offset());
            case TurnEvent.TIER -> data.put("tier", event.tier()).put("offset", event.offset());
            case TurnEvent.ERROR -> data.put("code", event.code());
            default -> {
                // done: only whether it was stopped; the stream builds its data from the references
                if (event.stopped()) {
                    data.put("stopped", true);
                }
            }
        }
        return data;
    }

    /** The event's data as one line of JSON. */
    static String dataLine(TurnEvent event) {
        return JSON.writeValueAsString(data(event));
    }

    /**
     * The data of a {@code done} event (Story 2.5), built when streamed from the turn's {@link Conversations.Ending}:
     * {@code {stopped, silent, modelKnowledge, references: [{number, kind, materialName, sectionPath, page, passageIds,
     * removed, tier?}]}}, {@code tier} (Story 3.7) only on a reference stored with one. {@code kind} (Story 4.3 part C)
     * is {@code passage} or {@code record}; a record's reference adds {@code recordId}, {@code recordType},
     * {@code name} and {@code fields: [{name, value}]}. From Story 5.1 part B {@code kind} may be {@code artifact}: a
     * cited artifact's reference carries {@code artifactId}, {@code artifactVersion}, {@code recordType}, {@code name},
     * {@code fields}, {@code removed} and {@code tier}, and none of {@code materialName}, {@code sectionPath},
     * {@code page} and {@code passageIds}. {@code stopped} (Story 2.6) is whether the GM stopped the
     * answer; {@code silent} is {@link #silent}: true exactly when it was not stopped, there is no reference, (Story
     * 3.8) no {@code model} tier event was stored and no {@code own} (contract 1.98.0) or {@code roll} (contract
     * 1.100.0) tier event was stored: a stopped answer is never the silent one, and neither is one that holds the GM's
     * own content or a roll. {@code modelKnowledge} is the
     * turn's frozen switch. {@code proposal: {name, recordType}} (Story 5.3 part B, {@code recordType} a key or null)
     * is present only when the turn has a stored proposal and is neither stopped nor silent: whether a draft is silent
     * is worked out here, so a silent draft's proposal is hidden here too, never when it is stored. {@code kind}
     * (contract 1.93.0) is the turn's kind as stored now, {@code question} or {@code draft}: a turn asked as
     * {@code auto} learns here what the worker decided.
     */
    static ObjectNode doneData(Conversations.Ending ending, boolean stopped) {
        List<TurnReference> references = ending.references();
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        boolean silent = !stopped && references.isEmpty() && !ending.modelTier() && !ending.unsourced();
        data.put("stopped", stopped);
        data.put("silent", silent);
        data.put("modelKnowledge", ending.modelKnowledge());
        data.put("kind", ending.kind().stored());
        Conversations.Proposal proposal = ending.proposal();
        if (proposal != null && !stopped && !silent) {
            data.putObject("proposal").put("name", proposal.name()).put("recordType", proposal.recordType());
        }
        ArrayNode list = data.putArray("references");
        for (TurnReference reference : references) {
            ObjectNode entry = list.addObject();
            entry.put("number", reference.number());
            entry.put("kind", reference.kind());
            TurnReference.Cited record = reference.record();
            if (TurnReference.ARTIFACT.equals(reference.kind())) {
                entry.put("artifactId", record.id().toString());
                entry.put("artifactVersion", record.artifactVersion());
                entry.put("recordType", record.type());
                entry.put("name", record.name());
                ArrayNode fields = entry.putArray("fields");
                record.fields().forEach(field -> fields.addObject().put("name", field.name())
                        .put("value", field.value()));
                entry.put("removed", reference.removed());
                if (reference.tier() != null) {
                    entry.put("tier", reference.tier());
                }
                continue;
            }
            if (record != null) {
                entry.put("recordId", record.id().toString());
                entry.put("recordType", record.type());
                entry.put("name", record.name());
                ArrayNode fields = entry.putArray("fields");
                record.fields().forEach(field -> fields.addObject().put("name", field.name())
                        .put("value", field.value()));
            }
            entry.put("materialName", reference.materialName());
            ArrayNode path = entry.putArray("sectionPath");
            reference.sectionPath().forEach(path::add);
            entry.put("page", reference.page());
            ArrayNode passages = entry.putArray("passageIds");
            reference.passageIds().forEach(id -> passages.add(id.toString()));
            entry.put("removed", reference.removed());
            if (reference.tier() != null) {
                entry.put("tier", reference.tier());
            }
        }
        return data;
    }

    /** Whether one of the events is a {@code model} tier marker (Story 3.8): a part from the model's own knowledge. */
    static boolean modelTier(List<TurnEvent> events) {
        return events.stream().anyMatch(event -> TurnEvent.TIER.equals(event.type())
                && TurnEvent.MODEL.equals(event.tier()));
    }

    /**
     * Whether one of the events is an {@code own} tier marker (contract 1.98.0): the turn's text holds the GM's own
     * content, which the worker wrote with no source.
     */
    static boolean ownContent(List<TurnEvent> events) {
        return events.stream().anyMatch(event -> TurnEvent.TIER.equals(event.type())
                && TurnEvent.OWN.equals(event.tier()));
    }

    /** Whether one of the events says that the turn's text holds dice the application rolled (contract 1.100.0). */
    static boolean rolled(List<TurnEvent> events) {
        return events.stream().anyMatch(event -> TurnEvent.TIER.equals(event.type())
                && TurnEvent.ROLL.equals(event.tier()));
    }

    /**
     * Whether the turn's text holds something worth showing that comes from no source: the GM's own content
     * ({@link #ownContent}) or a roll ({@link #rolled}).
     */
    static boolean unsourced(List<TurnEvent> events) {
        return ownContent(events) || rolled(events);
    }

    /**
     * The one rule of a silent turn, for every place that asks: a turn that ended {@code done} is silent exactly when
     * it was not stopped, has no source reference, has no {@code model} tier part while its model knowledge was on,
     * and (contract 1.98.0) has no {@code own} tier part nor (contract 1.100.0) a {@code roll} one. A silent turn's text is the sentence that the sources say
     * nothing: it is not shown, saved, bookmarked or counted as an answer. {@code events} are the turn's stored events.
     */
    static boolean silent(boolean stopped, boolean referenced, boolean modelKnowledge, List<TurnEvent> events) {
        return !stopped && !referenced && !(modelKnowledge && modelTier(events)) && !unsourced(events);
    }

    /** {@link #doneData} as one line of JSON. */
    static String doneLine(Conversations.Ending ending, boolean stopped) {
        return JSON.writeValueAsString(doneData(ending, stopped));
    }
}
