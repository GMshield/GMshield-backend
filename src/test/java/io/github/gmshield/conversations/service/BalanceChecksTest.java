package io.github.gmshield.conversations.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.gmshield.artifacts.service.Artifacts;
import io.github.gmshield.jobs.service.JobResultInvalid;
import io.github.gmshield.knowledge.service.CoreRecordTypes;
import io.github.gmshield.shared.service.Ids;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Story 7.6 part A: the record types a balance check is offered for, and the worker's result as the backend reads it
 * before any id is checked against the scope.
 */
class BalanceChecksTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void theCheckIsOfferedForItemsSpellsCreaturesAndApprovedTypesOnly() {
        assertThat(List.of("item", "spell", "creature", "talento", "t_3d6")).allMatch(Artifacts::balanceOffered);
        assertThat(List.of("rule", "note", "encounter", "dungeon", "character_sheet"))
                .noneMatch(Artifacts::balanceOffered);
        assertThat(CoreRecordTypes.KEYS.stream().filter(Artifacts::balanceOffered))
                .containsExactlyInAnyOrder("item", "spell", "creature");
        assertThat(Artifacts.balanceOffered(null)).isFalse();
    }

    @Test
    void aResultIsReadTrimmedWithItsIdsInOrderOnceEach() {
        UUID first = Ids.newId();
        UUID second = Ids.newId();
        BalanceCheckJobs.Reported read = BalanceCheckJobs.reported(json("{\"level\":\"  incomum \","
                + "\"comparableIds\":[\"" + second + "\",\"" + first + "\"],\"values\":[{\"name\":\" Bônus \","
                + "\"verdict\":\"above\",\"explanation\":\" Os incomuns dão +1. \"}]}"));
        assertThat(read.level()).isEqualTo("incomum");
        assertThat(read.comparableIds()).containsExactly(second, first);
        assertThat(read.values()).singleElement().satisfies(value -> {
            assertThat(value.name()).isEqualTo("Bônus");
            assertThat(value.verdict()).isEqualTo("above");
            assertThat(value.explanation()).isEqualTo("Os incomuns dão +1.");
        });
        // A null level is no level; its other parts are still read (the ids are checked all the same).
        BalanceCheckJobs.Reported none = BalanceCheckJobs.reported(json("{\"level\":null,\"comparableIds\":[],"
                + "\"values\":[]}"));
        assertThat(none.level()).isNull();
        assertThat(none.toString()).doesNotContain("incomum");
        // The limits: a level of 120 code points, an explanation of 300 and twelve values are kept.
        String values = "{\"name\":\"V\",\"verdict\":\"within\",\"explanation\":\"" + "é".repeat(300) + "\"}";
        BalanceCheckJobs.Reported widest = BalanceCheckJobs.reported(json("{\"level\":\"" + "é".repeat(120)
                + "\",\"comparableIds\":[],\"values\":[" + String.join(",", java.util.Collections.nCopies(12, values))
                + "]}"));
        assertThat(widest.values()).hasSize(12);
    }

    @Test
    void aMalformedResultIsRefusedWhole() {
        String id = Ids.newId().toString();
        String value = "{\"name\":\"Bônus\",\"verdict\":\"above\",\"explanation\":\"Acima.\"}";
        List<String> refused = List.of(
                "[]",
                "{\"comparableIds\":[],\"values\":[]}",
                "{\"level\":\"x\",\"values\":[]}",
                "{\"level\":\"x\",\"comparableIds\":[]}",
                "{\"level\":3,\"comparableIds\":[],\"values\":[]}",
                "{\"level\":\" \",\"comparableIds\":[],\"values\":[]}",
                "{\"level\":\"a\\nb\",\"comparableIds\":[],\"values\":[]}",
                "{\"level\":\"" + "a".repeat(121) + "\",\"comparableIds\":[],\"values\":[]}",
                "{\"level\":\"x\",\"comparableIds\":[\"" + id + "\",\"" + id + "\"],\"values\":[]}",
                "{\"level\":\"x\",\"comparableIds\":[\"nope\"],\"values\":[]}",
                "{\"level\":\"x\",\"comparableIds\":[1],\"values\":[]}",
                "{\"level\":\"x\",\"comparableIds\":[],\"values\":[1]}",
                "{\"level\":\"x\",\"comparableIds\":[],\"values\":[{\"name\":\"B\",\"verdict\":\"high\","
                        + "\"explanation\":\"x\"}]}",
                "{\"level\":\"x\",\"comparableIds\":[],\"values\":[{\"name\":\"B\",\"verdict\":\"above\"}]}",
                "{\"level\":\"x\",\"comparableIds\":[],\"values\":[{\"name\":\"" + "b".repeat(121)
                        + "\",\"verdict\":\"above\",\"explanation\":\"x\"}]}",
                "{\"level\":\"x\",\"comparableIds\":[],\"values\":[{\"name\":\"B\",\"verdict\":\"above\","
                        + "\"explanation\":\"" + "x".repeat(301) + "\"}]}",
                "{\"level\":\"x\",\"comparableIds\":[],\"values\":["
                        + String.join(",", java.util.Collections.nCopies(13, value)) + "]}");
        for (String result : refused) {
            assertThatThrownBy(() -> BalanceCheckJobs.reported(json(result))).as(result)
                    .isInstanceOf(JobResultInvalid.class);
        }
        assertThatThrownBy(() -> BalanceCheckJobs.reported(null)).isInstanceOf(JobResultInvalid.class);
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }
}
