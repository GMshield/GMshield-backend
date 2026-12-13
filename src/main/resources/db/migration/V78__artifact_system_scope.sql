-- Contract 1.99.0: the GM makes an artifact valid for its whole game system instead of its campaign only.
-- artifact_system_scope: one row per artifact (artifact_id, a record of its own campaign) whose scope is the system; no
-- row is the campaign's scope, which every artifact before V78 has, so nothing is filled here. While the row is there,
-- the live artifact is a source of the system tier of every other readable campaign of the owner in the artifact's
-- system, exactly as if it were shared with each (artifact_share, V52). Which campaigns those are is worked out when it
-- is read, never stored: a campaign created later has the artifact with nothing written for it. The shares are another
-- table and stay as they are, so going back to the campaign's scope leaves the artifact shared with the campaigns the GM
-- had named.
-- No system id is stored: the artifact's campaign names it, and a campaign never changes system.
-- The key includes the owner, as every library key does, and cascades, as artifact_share's: the artifact's row removed
-- (its deletion's pass, its campaign's or its system's deletion) takes this row with it. The service deletes it first.
-- The index on the owner serves the one read every resolved scope makes: the owner's artifacts of the system's scope.
-- Rolling back past V78: the previous backend release neither reads nor writes this table, so such an artifact simply is
-- its campaign's (and its shares') again, and rolling forward brings its scope back. Nothing has to be dropped before
-- running that release: no deletion it makes is refused by this table, since its only key cascades. To drop it for good:
--   drop table artifact_system_scope;
-- Structure only: no trigger, procedure or row-level security.
create table artifact_system_scope (
    artifact_id uuid        not null,
    owner_id    uuid        not null,
    created_at  timestamptz not null,
    constraint artifact_system_scope_pkey primary key (artifact_id),
    constraint artifact_system_scope_artifact_fkey foreign key (owner_id, artifact_id) references record (owner_id, id)
        on delete cascade
);

create index artifact_system_scope_owner on artifact_system_scope (owner_id);
