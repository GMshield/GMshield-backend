-- A running summary of a chat's older turns (internal contract 1.37.0; the public contract does not change).
-- Each question of a conversation hands the model its last 6 shown, done turns (the history). The turns that left that
-- window are folded, by the worker, into one bounded summary kept with the conversation:
--   summary                 the summary's text (at most 2,400 code points), the GM's content derived from their turns:
--                           stored only encrypted through the vault, bound to the entity "conversation", the field
--                           "summary", the row and the owner; never matched in SQL, never logged, never shown;
--   summary_through_turn_id the last turn the summary covers (by value: no reference, so a turn's removal with its
--                           conversation needs no order), and summary_through_at, that turn's created_at: every shown,
--                           done turn of the conversation at or before it, in (created_at, id) order, is in the summary;
--   summary_epoch           raised by every change of the summary (stored or cleared) and by every dismissal or restore
--                           of a turn of the conversation. A claim's input carries it in its token, and a new summary is
--                           stored only by an update that finds it unchanged, so a late, repeated or concurrent report
--                           never moves the pointer back and never stores text of a turn dismissed meanwhile.
-- The summary and its pointer are set and cleared together (the check below). They are cleared, in the transaction
-- that makes the change, when a turn at or before the pointer is dismissed or restored; the next claims build the
-- summary again from the shown turns. They go with the row: a conversation's, a campaign's, a system's or an account's
-- deletion removes them. A rename, a question asked and the deleting state do not touch them: only the store's bulk
-- updates write the four columns.
-- Additive: the previous backend release neither reads nor writes these columns (its inserts take the defaults, its
-- rename writes only the columns it maps). It also does not clear a summary when a turn is dismissed, so after rolling
-- the backend back past V77, and before rolling forward again, clear them (the next questions rebuild them):
--   update conversation set summary = null, summary_through_turn_id = null, summary_through_at = null,
--                           summary_epoch = summary_epoch + 1;
-- To remove them: alter table conversation drop constraint conversation_summary_check, drop column summary,
--   drop column summary_through_turn_id, drop column summary_through_at, drop column summary_epoch;
-- Structure only: no trigger, procedure or row-level security.
alter table conversation
    add column summary                 bytea,
    add column summary_through_turn_id uuid,
    add column summary_through_at      timestamptz,
    add column summary_epoch           bigint not null default 0,
    add constraint conversation_summary_check check (
        (summary is null) = (summary_through_turn_id is null)
        and (summary is null) = (summary_through_at is null));
