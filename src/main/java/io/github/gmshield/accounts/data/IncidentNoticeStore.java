package io.github.gmshield.accounts.data;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The table {@code incident_notice} (Story 10.3): at most one row is shown (not withdrawn) at a time. */
public interface IncidentNoticeStore {

    /** The notice shown now, if any. */
    Optional<IncidentNoticeRow> shown();

    /** The notice published last, shown or withdrawn, if any. */
    Optional<IncidentNoticeRow> latest();

    /**
     * The notice {@code id}, its row locked until the transaction ends ({@code select … for update}), so a withdrawal and
     * a mail of its sending never overlap.
     */
    Optional<IncidentNoticeRow> lock(UUID id);

    /** Stores a new notice; false, and nothing stored, when another one is shown already. */
    boolean insert(IncidentNoticeRow row);

    /** Replaces the withdrawal and the mailing of the row {@code row.id()}; the texts and the publication never change. */
    void update(IncidentNoticeRow row);

    /** The ids of the notices being mailed: shown, in state {@code sending}. */
    List<UUID> sending();
}
