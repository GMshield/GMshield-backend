/**
 * What other modules may use of {@code knowledge}: nothing yet but the deletion handler, which {@code library} finds as a
 * bean. Story 4.2's internal API reads the record types through {@link io.github.gmshield.knowledge.service.Ontology}.
 * Story 5.1: the {@code artifacts} module stores and reads an artifact's identity through
 * {@link io.github.gmshield.knowledge.service.ArtifactRecords}. Story 5.5 part A: it marks, unmarks and reads an
 * artifact's override, and lists the records it can override, through
 * {@link io.github.gmshield.knowledge.service.RecordRelations}; from part B, its relations too. Story 8.6 part C: the
 * {@code exports} module reads, for the data export, each system's record types
 * ({@link io.github.gmshield.knowledge.service.Ontology#recordTypes}) and terms
 * ({@link io.github.gmshield.knowledge.service.Terms#terms}), the records the GM corrected
 * ({@link io.github.gmshield.knowledge.service.Records#corrected}), and the record each artifact overrides
 * ({@link io.github.gmshield.knowledge.service.RecordRelations#overrides} and {@code mark}).
 */
@org.springframework.modulith.NamedInterface("service")
package io.github.gmshield.knowledge.service;
