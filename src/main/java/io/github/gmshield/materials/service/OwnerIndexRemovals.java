package io.github.gmshield.materials.service;

import io.github.gmshield.jobs.service.JobHandler;
import io.github.gmshield.jobs.service.JobRef;
import io.github.gmshield.jobs.service.Jobs;
import io.github.gmshield.jobs.service.Lane;
import io.github.gmshield.library.service.SystemDeletion;
import io.github.gmshield.shared.service.OwnerContext;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The removal of every index point of a deleted account (Story 8.7, internal contract 1.31.0): the job kind
 * {@value #KIND} on the ingestion lane, as {@link IndexRemovals}. At the claim the worker gets {@code owner} (the job's
 * owner, the account's id) and deletes every point whose {@code owner} matches, by a filter on the owner alone: safe to
 * repeat, whatever the points' sources. Nothing is recorded besides the job: its input is its owner.
 *
 * <p>{@link #state} is what the account's deletion waits on ({@link SystemMaterialsDeletion#finish}): done once a job
 * of the owner is done; waiting while one has not ended; otherwise (none yet, or each one failed or was cancelled) a new
 * job is created, so a failure is retried by the next pass until one is done. A job the worker fails with a retry is
 * offered again by {@code jobs} itself, up to its attempts.
 */
@Service
public class OwnerIndexRemovals implements JobHandler {

    public static final String KIND = SystemDeletion.ACCOUNT_INDEX_REMOVAL;
    private static final List<String> UNENDED = List.of("waiting", "offered", "running");
    private static final Logger log = LoggerFactory.getLogger(OwnerIndexRemovals.class);

    private final Jobs jobs;

    OwnerIndexRemovals(Jobs jobs) {
        this.jobs = jobs;
    }

    /** Where the bound owner's index removal stands. */
    enum State { DONE, RUNNING, STARTED }

    /**
     * In the caller's transaction: {@code DONE} when a job of the owner of this kind is done, {@code RUNNING} while one
     * has not ended, else a new job ({@code STARTED}).
     */
    State state() {
        UUID owner = OwnerContext.require();
        List<String> states = jobs.statesOfKind(KIND);
        if (states.contains("done")) {
            return State.DONE;
        }
        if (states.stream().anyMatch(UNENDED::contains)) {
            return State.RUNNING;
        }
        UUID jobId = jobs.create(KIND, job -> { }).id();
        log.atInfo().addKeyValue("ownerId", owner).addKeyValue("jobId", jobId).addKeyValue("attempts", states.size())
                .log("index.owner_removal_created");
        return State.STARTED;
    }

    /** In the caller's transaction: the owner's jobs of this kind go, once one is done. Answers how many. */
    int deleteJobs() {
        return jobs.deleteOfKind(KIND);
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public Lane lane() {
        return Lane.INGESTION;
    }

    @Override
    public JsonNode input(JobRef job) {
        ObjectNode input = JsonNodeFactory.instance.objectNode();
        input.put("owner", job.ownerId().toString());
        return input;
    }

    @Override
    public void completed(JobRef job, JsonNode result) {
        log.atInfo().addKeyValue("jobId", job.id()).log("index.owner_removal_done");
    }

    @Override
    public void failed(JobRef job, String code) {
        log.atWarn().addKeyValue("jobId", job.id()).addKeyValue("code", code).log("index.owner_removal_failed");
    }
}
