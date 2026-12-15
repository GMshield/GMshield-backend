package io.github.gmshield.conversations.service;

import io.github.gmshield.conversations.data.ConversationRow;
import io.github.gmshield.conversations.data.ConversationStore;
import io.github.gmshield.conversations.data.TurnRow;
import io.github.gmshield.jobs.service.JobEventBatch;
import io.github.gmshield.jobs.service.JobHandler;
import io.github.gmshield.jobs.service.JobPassage;
import io.github.gmshield.jobs.service.JobPassageSection;
import io.github.gmshield.jobs.service.JobRecord;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.JobResultInvalid;
import io.github.gmshield.jobs.service.JobTerms;
import io.github.gmshield.jobs.service.Lane;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The job of kind {@value #KIND} (public contract 1.93.0, internal contract 1.34.0): a turn the GM asked without
 * saying whether it is a question or a request for content ({@link TurnKind#AUTO}), on the interactive lane, calling a
 * model. The worker decides which of the two it is, then answers it as a {@value AnswerJobs#KIND} job or writes it as a
 * {@value DraftJobs#KIND} job would.
 *
 * <p>This handler is the draft's ({@link DraftJobs}) under another kind, with two differences:
 * <ul>
 *   <li>{@link #input} adds {@code area}, the conversation's area word: data for the model that decides, and for the
 *       draft's instructions (a request in Criação de Monstros is for a creature unless it says otherwise).</li>
 *   <li>{@link #completed} reads {@code result.kind}: {@code draft} makes the turn a draft
 *       ({@link ConversationStore#markDraft}) before its proposal, its references and {@code done} are stored, so no
 *       reader sees it done as a question; {@code question}, or no result or kind (a stop before the decision, say),
 *       leaves it the question it was stored as. Anything else is refused ({@link JobResultInvalid}:
 *       {@code job.result_invalid}, nothing changes). A stopped turn has ended already; its kind is still set, so the
 *       turn reads as what was being written.</li>
 * </ul>
 * A turn is asked this way in every area ({@link Conversations#ask}); until public contract 1.97.0 (internal contract
 * 1.36.0), {@code auto} in {@code rules} was a question with a {@value AnswerJobs#KIND} job, so the input's
 * {@code area} was never {@code rules}. Lines carry ids and the decided kind only.
 */
@Service
public class TurnJobs implements JobHandler {

    public static final String KIND = "conversation.turn";
    private static final String KIND_INVALID = "conversations.kind_invalid";
    private static final Logger log = LoggerFactory.getLogger(TurnJobs.class);

    private final DraftJobs drafts;
    private final AnswerJobs answers;
    private final ConversationStore store;

    TurnJobs(DraftJobs drafts, AnswerJobs answers, ConversationStore store) {
        this.drafts = drafts;
        this.answers = answers;
        this.store = store;
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public Lane lane() {
        return Lane.INTERACTIVE;
    }

    @Override
    public boolean callsModel(JobRef job) {
        return drafts.callsModel(job);
    }

    @Override
    public JsonNode input(JobRef job) {
        JsonNode input = drafts.input(job);
        if (input instanceof ObjectNode object) {
            // Any state, as the draft's campaign: a call under way when the conversation turned deleting ends normally.
            object.put("area", store.findConversationAnyState(turnOf(job).conversationId()).map(ConversationRow::area)
                    .orElseThrow(() -> new IllegalStateException("conversations.conversation_missing")));
        }
        return input;
    }

    @Override
    public List<JobPassage> passages(JobRef job, List<UUID> ids) {
        return drafts.passages(job, ids);
    }

    @Override
    public List<JobPassageSection> passageSections(JobRef job, List<UUID> ids) {
        return drafts.passageSections(job, ids);
    }

    @Override
    public List<JobPassageSection> passageChapters(JobRef job, List<UUID> ids) {
        return drafts.passageChapters(job, ids);
    }

    @Override
    public List<JobRecord> records(JobRef job, List<UUID> ids) {
        return drafts.records(job, ids);
    }

    @Override
    public JobTerms terms(JobRef job) {
        return drafts.terms(job);
    }

    @Override
    public void events(JobRef job, JobEventBatch batch) {
        drafts.events(job, batch);
    }

    @Override
    public boolean delivered(JobRef job) {
        return drafts.delivered(job);
    }

    @Override
    public boolean stopRequested(JobRef job) {
        return drafts.stopRequested(job);
    }

    @Override
    public void completed(JobRef job, JsonNode result) {
        if (!draft(result)) {
            answers.completed(job, result);
            return;
        }
        TurnRow turn = turnOf(job);
        if (!store.markDraft(turn.id())) {
            throw new IllegalStateException("conversations.turn_missing");
        }
        log.atInfo().addKeyValue("jobId", job.id()).addKeyValue("turnId", turn.id())
                .addKeyValue("kind", TurnRow.DRAFT).log("conversation.kind_decided");
        drafts.completed(job, result);
    }

    /** Whether the result says the worker wrote a draft, as the class says. */
    private static boolean draft(JsonNode result) {
        JsonNode kind = result == null || result.isNull() ? null : result.get("kind");
        if (kind == null || kind.isNull()) {
            return false;
        }
        if (kind.isString() && TurnRow.DRAFT.equals(kind.asString())) {
            return true;
        }
        if (kind.isString() && TurnRow.QUESTION.equals(kind.asString())) {
            return false;
        }
        throw new JobResultInvalid(KIND_INVALID);
    }

    private TurnRow turnOf(JobRef job) {
        return store.turnOfJob(job.id()).orElseThrow(() -> new IllegalStateException("conversations.turn_missing"));
    }

    @Override
    public void failed(JobRef job, String code) {
        drafts.failed(job, code);
    }
}
