-- Story 8.7 part A (LGPD's right to erasure): deleting an account becomes the recorded, resumable process of Story 3.1
-- part B (V22), of kind 'account' (target: the account's own id, which is also its owner_id). The account's
-- confirmation makes it 'deleting' (a state V2's check has allowed from the start), replaces its username, email and
-- Google-id fingerprints by its own id (16 bytes, never a keyed fingerprint's 32, as V22 does for a deleting system's
-- name) so the username and the address are free at once, and records the deletion in that same transaction; its
-- sessions end in Redis after the commit (and every session check refuses a 'deleting' account from the commit on). The pass then removes every row and file of the owner, module by module, the owner's index points
-- through one 'index.owner_removal' job, then its data key, then the account row with its deletion row.
-- deletion.kind now allows 'account' beside 'system', 'campaign', 'material', 'version', 'conversation', 'artifact' and
-- 'shield'.
-- Rolling back past V63 is not safe while an account deletion is pending: the previous backend release cannot run an
-- 'account' row, and the account would stay 'deleting' (refused at sign-in, but never removed). Before rolling back,
-- let every pending 'account' deletion finish (no deletion row of kind 'account' with done_at null), then restore the
-- previous structure:
--   alter table deletion drop constraint deletion_kind_check, add constraint deletion_kind_check
--       check (kind in ('system', 'campaign', 'material', 'version', 'conversation', 'artifact', 'shield'));
-- Structure only: no trigger, procedure or row-level security.
alter table deletion
    drop constraint deletion_kind_check,
    add constraint deletion_kind_check check (
        kind in ('system', 'campaign', 'material', 'version', 'conversation', 'artifact', 'shield', 'account'));
