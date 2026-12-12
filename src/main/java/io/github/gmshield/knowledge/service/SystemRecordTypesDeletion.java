package io.github.gmshield.knowledge.service;

import io.github.gmshield.knowledge.data.KnowledgeOwnerRows;
import io.github.gmshield.knowledge.data.KnowledgeStore;
import io.github.gmshield.knowledge.data.OntologyStore;
import io.github.gmshield.library.service.SystemDeletionHandler;
import io.github.gmshield.shared.service.OwnerContext;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The ontology's part of a system's deletion (Story 4.1, AD-22), as the owner of the work: when a system goes, its record
 * types, before the system's own row (the key on (owner, system) needs it). From Story 4.4 its term aliases, terms,
 * record types and proposals, in that order (each names the ones after it). A campaign's deletion, a material's, a
 * version's or a conversation's takes nothing here. It counts nothing (no dialog names record types) and cancels
 * nothing (no job is the ontology's), and its removal, in one transaction, is safe to repeat. Story 8.7: an account's
 * deletion takes every row of the module of the owner ({@link KnowledgeOwnerRows}): its records of every kind (extracted
 * ones, tombstones and artifacts) with their relations and passage links, its terms, record types and proposals (from
 * V76 with their advices, whose jobs the {@code jobs} module cancels and removes with the owner's other jobs; a system's
 * deletion drops its proposals' advices and cancels their unended jobs, {@link ProposalAdvices#dropOfSystem}).
 */
@Service
@Order(SystemDeletionHandler.ORDER_KNOWLEDGE)
class SystemRecordTypesDeletion implements SystemDeletionHandler {

    /** The part this handler names; no dialog shows it, so it always counts 0. */
    static final String PART = "recordTypes";
    private static final Logger log = LoggerFactory.getLogger(SystemRecordTypesDeletion.class);

    private final KnowledgeStore store;
    private final OntologyStore ontology;
    private final ObjectProvider<PlatformTransactionManager> transactions;
    private final KnowledgeOwnerRows ownerRows;
    private final ProposalAdvices advices;

    SystemRecordTypesDeletion(KnowledgeStore store, OntologyStore ontology,
                              ObjectProvider<PlatformTransactionManager> transactions, KnowledgeOwnerRows ownerRows,
                              ProposalAdvices advices) {
        this.ownerRows = ownerRows;
        this.advices = advices;
        this.store = store;
        this.ontology = ontology;
        this.transactions = transactions;
    }

    @Override
    public String part() {
        return PART;
    }

    @Override
    public long count(Going going) {
        return 0;
    }

    @Override
    public Optional<Instant> prepare(Going going) {
        return Optional.empty();
    }

    @Override
    public void remove(Going going) {
        UUID owner = OwnerContext.require();
        if (going.ofAccount()) {
            Integer removed = new TransactionTemplate(transactions.getObject())
                    .execute(status -> ownerRows.deleteAll(owner));
            going.about(log.atInfo().addKeyValue("ownerId", owner)).addKeyValue("rows", removed)
                    .log("knowledge.deletion_removed");
            return;
        }
        if (going.systemId() == null) {
            return;
        }
        new TransactionTemplate(transactions.getObject()).executeWithoutResult(status -> {
            ontology.deleteTermsOfSystem(going.systemId());
            store.deleteOfSystem(going.systemId());
            // V76: the proposals' advices first, their unended jobs cancelled.
            advices.dropOfSystem(going.systemId());
            ontology.deleteProposalsOfSystem(going.systemId());
        });
        going.about(log.atInfo().addKeyValue("ownerId", owner)).log("knowledge.deletion_removed");
    }
}
