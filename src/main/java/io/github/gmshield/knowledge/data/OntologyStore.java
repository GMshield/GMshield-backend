package io.github.gmshield.knowledge.data;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code proposal}, {@code term} and {@code term_alias} (Story 4.4, V39) and {@code proposal_advice} (V76), always within the owner of the work: every
 * read sees that owner's rows only, and an insert for another owner is refused. Lookups are exact, by id or by key:
 * there is no text search. Writes join the caller's transaction, which must exist. The store does not know whether a
 * system is ready or being deleted, nor a material's: the service checks them first.
 */
public interface OntologyStore {

    // --- proposals

    /**
     * Stores a new proposal of the current owner. Throws {@link KnowledgeConflict} ({@code NAME_TAKEN}) when the system
     * already has a proposal of that material with this name fingerprint.
     */
    void insertProposal(ProposalRow row);

    /** The current owner's proposal with this id; empty for an unknown id or another owner's. */
    Optional<ProposalRow> findProposal(UUID id);

    /** The current owner's proposals with these ids, in no order; unknown ids are left out. */
    List<ProposalRow> findProposals(Collection<UUID> ids);

    /** The current owner's proposal of the system and material with this name fingerprint, whatever its state. */
    Optional<ProposalRow> findProposal(UUID systemId, UUID materialId, byte[] nameFingerprint);

    /** The current owner's pending proposals of the system, oldest first, the {@code offset} first ones skipped. */
    List<ProposalRow> pendingOfSystem(UUID systemId, int offset, int limit);

    long pendingCountOfSystem(UUID systemId);

    /** The current owner's pending proposals of the material, oldest first, the {@code offset} first ones skipped. */
    List<ProposalRow> pendingOfMaterial(UUID materialId, int offset, int limit);

    long pendingCountOfMaterial(UUID materialId);

    /**
     * The pending proposal {@code id}'s examples become {@code examples} and its material version {@code versionId}
     * (its version rises by one); empty for an unknown id, another owner's or one no longer pending.
     */
    Optional<ProposalRow> replaceExamples(UUID id, UUID versionId, byte[] examples);

    /**
     * Decides the current owner's proposal {@code id} on {@code version}: it takes {@code state} and {@code decidedAt},
     * and its version rises by one; answers it as stored, empty for an unknown id or another owner's. Throws
     * {@link KnowledgeConflict} ({@code STALE_VERSION}) when it is not at {@code version} or no longer pending.
     */
    Optional<ProposalRow> decide(UUID id, long version, String state, Instant decidedAt);

    /**
     * The version's pending proposals go, and the others no longer name the version; answers how many went. Safe to
     * repeat.
     */
    int clearVersion(UUID versionId);

    /**
     * The material's proposals that were not approved go (an alias merged from one keeps its term and loses its
     * proposal), and the approved ones no longer name the material or a version; answers how many went.
     */
    int clearMaterial(UUID materialId);

    /** Deletes every proposal of the current owner's system; safe to repeat. Terms and types that name them go first. */
    void deleteProposalsOfSystem(UUID systemId);

    // --- advice on proposals (V76)

    /** Stores a new advice of the current owner; its proposal has none yet. */
    void insertAdvice(ProposalAdviceRow row);

    /** The current owner's advice of this proposal; empty when it has none. */
    Optional<ProposalAdviceRow> adviceOfProposal(UUID proposalId);

    /** The current owner's advices of these proposals, in no order. */
    List<ProposalAdviceRow> advicesOfProposals(Collection<UUID> proposalIds);

    /** The current owner's advice asked through this job. */
    Optional<ProposalAdviceRow> adviceOfJob(UUID jobId);

    /** The current owner's advices of the proposals this material version raised. */
    List<ProposalAdviceRow> advicesOfVersion(UUID versionId);

    /** The current owner's advices of the material's proposals. */
    List<ProposalAdviceRow> advicesOfMaterial(UUID materialId);

    /** The current owner's advices of the system's proposals. */
    List<ProposalAdviceRow> advicesOfSystem(UUID systemId);

    /**
     * The current owner's advice {@code ended.id()} takes the state, code, action, name, target and reason of
     * {@code ended}; false for an unknown advice or another owner's.
     */
    boolean endAdvice(ProposalAdviceRow ended);

    /** Deletes the current owner's advice; false when there is no such advice. */
    boolean deleteAdvice(UUID id);

    // --- terms and their aliases

    /**
     * Stores a new term of the current owner. Throws {@link KnowledgeConflict} ({@code NAME_TAKEN}) when another term of
     * the system has its name fingerprint.
     */
    void insertTerm(TermRow row);

    /** The current owner's term with this id; empty for an unknown id or another owner's. */
    Optional<TermRow> findTerm(UUID id);

    /** The current owner's terms of the system, oldest first (ascending id), the {@code offset} first ones skipped. */
    List<TermRow> termsOf(UUID systemId, int offset, int limit);

    long termCount(UUID systemId);

    /**
     * Stores a new alias of the current owner. Throws {@link KnowledgeConflict} ({@code NAME_TAKEN}) when another alias
     * of the system has its name fingerprint.
     */
    void insertAlias(TermAliasRow row);

    /**
     * The current owner's aliases of these terms, oldest first (ascending id: a stable order, the order of creation
     * for aliases made in different milliseconds, which a merge at a time always are).
     */
    List<TermAliasRow> aliasesOf(Collection<UUID> termIds);

    /**
     * The current owner's terms with these ids (Story 4.6), oldest first (ascending id); unknown ids are left out.
     */
    List<TermRow> findTerms(Collection<UUID> ids);

    /**
     * The current owner's terms of the system whose name fingerprint is one of {@code nameFingerprints} (Story 4.6: a
     * fingerprint-IN equality, never a text search), oldest first.
     */
    List<TermRow> termsNamed(UUID systemId, Collection<byte[]> nameFingerprints);

    /**
     * The current owner's aliases of the system whose name fingerprint is one of {@code nameFingerprints} (Story 4.6),
     * oldest first.
     */
    List<TermAliasRow> aliasesNamed(UUID systemId, Collection<byte[]> nameFingerprints);

    /** Whether a term or an alias of the current owner's system has this name fingerprint. */
    boolean termNameTaken(UUID systemId, byte[] nameFingerprint);

    /** Deletes every alias, then every term, of the current owner's system; safe to repeat. */
    void deleteTermsOfSystem(UUID systemId);
}
