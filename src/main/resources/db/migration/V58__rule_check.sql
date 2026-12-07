-- Story 7.5 part A (AD-9, AD-11): the GM checks a rule artifact against the rule records of its campaign's scope.
-- rule_check is one check of one rule artifact (artifact_id, a row of record with a campaign) at the version it was
-- asked on (artifact_version). Part B: a check of a rule not saved yet (its text typed in a save confirmation or the
-- hand-written form) has neither (both null); the save that names it links it to the new artifact at version 1, once.
-- content is the rule as it was checked (its name and text, one JSON object), stored only
-- encrypted through the vault, bound to the entity "rule_check", the field "content", the row and the owner; it is never
-- matched in SQL. state is pending until its job of kind 'rule.check' ends: done with its conflicts, or failed with the
-- job's code. A new check of an artifact replaces its earlier ones (their unended jobs are cancelled first).
-- rule_check_conflict is one conflict of a done check, numbered 1..n: the record the rule contradicts (record_id, an
-- extracted record or an artifact, kept by value with no reference, so a record removed later still shows), its type
-- key, and, encrypted under the check (entity "rule_check_conflict", the field with the number, e.g. "name:2"), its
-- name, its fields, the model's one sentence (disagreement) and, for an extracted record, its material's name and
-- section path. Its place (version_id, material_id, page, passage_ids) and tier are kept by value like turn_reference's
-- (V18, V28, V38, V44); an artifact's conflict has artifact_version instead of a place.
-- Both are library tables: each row carries its owner, filled and filtered by Hibernate @TenantId, and every key and
-- reference includes it, as in V17. A check goes with its artifact and with its campaign (ON DELETE CASCADE), its
-- conflicts with their check.
-- Rolling back past V58: the previous backend release neither reads nor writes these tables and has no handler for the
-- kind 'rule.check', so first cancel every unended job of that kind, with the backend stopped:
--   update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
--                  outcome_code = null, updated_at = now()
--    where kind = 'rule.check' and state in ('waiting', 'offered', 'running');
-- then, to remove them: drop table rule_check_conflict; drop table rule_check;
-- Structure only: no trigger, procedure or row-level security.
create table rule_check (
    id               uuid        primary key,
    owner_id         uuid        not null,
    campaign_id      uuid        not null,
    artifact_id      uuid,
    artifact_version integer     check (artifact_version >= 1),
    job_id           uuid        not null,
    content          bytea       not null,
    state            varchar(16) not null,
    code             varchar(64),
    created_at       timestamptz not null,
    constraint rule_check_owner_id_key unique (owner_id, id),
    constraint rule_check_owner_job_key unique (owner_id, job_id),
    constraint rule_check_state_check check (state in ('pending', 'done', 'failed')),
    constraint rule_check_code_check check ((state = 'failed') = (code is not null)),
    constraint rule_check_artifact_check check ((artifact_id is null) = (artifact_version is null)),
    constraint rule_check_campaign_fkey foreign key (owner_id, campaign_id) references campaign (owner_id, id)
        on delete cascade,
    constraint rule_check_artifact_fkey foreign key (owner_id, artifact_id) references record (owner_id, id)
        on delete cascade
);

create index rule_check_owner_artifact on rule_check (owner_id, artifact_id, created_at);

create table rule_check_conflict (
    check_id         uuid        not null,
    owner_id         uuid        not null,
    number           integer     not null check (number >= 1),
    record_id        uuid        not null,
    record_type      varchar(32) not null constraint rule_check_conflict_record_type_check check (
        record_type ~ '^[a-z][a-z0-9_]{0,31}$'),
    name             bytea       not null,
    record_fields    bytea       not null,
    disagreement     bytea       not null,
    tier             varchar(16) not null constraint rule_check_conflict_tier_check check (
        tier in ('campaign', 'system', 'other')),
    version_id       uuid,
    material_id      uuid,
    page             integer     check (page >= 1),
    passage_ids      uuid[]      check (cardinality(passage_ids) >= 1),
    material_name    bytea,
    section_path     bytea,
    artifact_version integer     check (artifact_version >= 1),
    created_at       timestamptz not null,
    constraint rule_check_conflict_pkey primary key (check_id, number),
    constraint rule_check_conflict_record_key unique (check_id, record_id),
    constraint rule_check_conflict_check_fkey foreign key (owner_id, check_id) references rule_check (owner_id, id)
        on delete cascade,
    constraint rule_check_conflict_kind_check check (
        (artifact_version is null and version_id is not null and material_id is not null and page is not null
            and passage_ids is not null and material_name is not null and section_path is not null)
        or (artifact_version is not null and version_id is null and material_id is null and page is null
            and passage_ids is null and material_name is null and section_path is null))
);
