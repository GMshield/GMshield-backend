-- Story 7.6 part A (AD-9, AD-11, FR-54): the GM checks an artifact's balance against the records of its own type and of
-- the same level or tier in its campaign's scope. balance_check is one check of one artifact (artifact_id, a row of
-- record with a campaign) at the version it was asked on (artifact_version), of the type that version had
-- (record_type, a core key item, spell or creature, or an approved type's key). Part B: a check of content not saved
-- yet has neither (both null) until the save that names it links it, as V58's rule_check.
-- content is the artifact as it was checked (its name and text, one JSON object), stored only encrypted through the
-- vault, bound to the entity "balance_check", the field "content", the row and the owner; it is never matched in SQL.
-- state is pending until its job of kind 'balance.check' ends: done with its outcome, or failed with the job's code.
-- outcome is no_level (the sources give the content no level or tier), too_few (fewer than three comparable records:
-- the records found are kept, the values are not) or verdict (the records and the values). level is the level or tier
-- as the sources name it, encrypted (entity "balance_check", field "level"); null unless the outcome is too_few or
-- verdict. A new check of an artifact replaces its earlier ones (their unended jobs are cancelled first).
-- balance_check_record is one comparable record of a done check, numbered 1..n, kept by value as V58's
-- rule_check_conflict without the sentence: its id, type key, tier, place (or an artifact's artifact_version) and,
-- encrypted under the check (entity "balance_check_record", the field with the number, e.g. "name:2"), its name, its
-- fields and, for an extracted record, its material's name and section path.
-- balance_check_value is one value of a verdict, numbered 1..n: the value's name and the model's one line explaining
-- the range in words, encrypted (entity "balance_check_value", "name:<n>" and "explanation:<n>"), and its verdict
-- (within, above or below).
-- All are library tables: each row carries its owner, filled and filtered by Hibernate @TenantId, and every key and
-- reference includes it, as in V17. A check goes with its artifact and with its campaign (ON DELETE CASCADE), its
-- records and values with their check.
-- Rolling back past V59: the previous backend release neither reads nor writes these tables and has no handler for the
-- kind 'balance.check', so first cancel every unended job of that kind, with the backend stopped:
--   update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
--                  outcome_code = null, updated_at = now()
--    where kind = 'balance.check' and state in ('waiting', 'offered', 'running');
-- then, to remove them: drop table balance_check_value; drop table balance_check_record; drop table balance_check;
-- Structure only: no trigger, procedure or row-level security.
create table balance_check (
    id               uuid        primary key,
    owner_id         uuid        not null,
    campaign_id      uuid        not null,
    artifact_id      uuid,
    artifact_version integer     check (artifact_version >= 1),
    record_type      varchar(32) not null constraint balance_check_record_type_check check (
        record_type ~ '^[a-z][a-z0-9_]{0,31}$'),
    job_id           uuid        not null,
    content          bytea       not null,
    state            varchar(16) not null,
    code             varchar(64),
    outcome          varchar(16),
    level            bytea,
    created_at       timestamptz not null,
    constraint balance_check_owner_id_key unique (owner_id, id),
    constraint balance_check_owner_job_key unique (owner_id, job_id),
    constraint balance_check_state_check check (state in ('pending', 'done', 'failed')),
    constraint balance_check_code_check check ((state = 'failed') = (code is not null)),
    constraint balance_check_outcome_check check (
        ((state = 'done') = (outcome is not null)) and (outcome is null or outcome in ('verdict', 'too_few', 'no_level'))),
    constraint balance_check_level_check check (
        (level is not null) = (outcome is not null and outcome <> 'no_level')),
    constraint balance_check_artifact_check check ((artifact_id is null) = (artifact_version is null)),
    constraint balance_check_campaign_fkey foreign key (owner_id, campaign_id) references campaign (owner_id, id)
        on delete cascade,
    constraint balance_check_artifact_fkey foreign key (owner_id, artifact_id) references record (owner_id, id)
        on delete cascade
);

create index balance_check_owner_artifact on balance_check (owner_id, artifact_id, created_at);

create table balance_check_record (
    check_id         uuid        not null,
    owner_id         uuid        not null,
    number           integer     not null check (number >= 1),
    record_id        uuid        not null,
    record_type      varchar(32) not null constraint balance_check_record_record_type_check check (
        record_type ~ '^[a-z][a-z0-9_]{0,31}$'),
    name             bytea       not null,
    record_fields    bytea       not null,
    tier             varchar(16) not null constraint balance_check_record_tier_check check (
        tier in ('campaign', 'system', 'other')),
    version_id       uuid,
    material_id      uuid,
    page             integer     check (page >= 1),
    passage_ids      uuid[]      check (cardinality(passage_ids) >= 1),
    material_name    bytea,
    section_path     bytea,
    artifact_version integer     check (artifact_version >= 1),
    created_at       timestamptz not null,
    constraint balance_check_record_pkey primary key (check_id, number),
    constraint balance_check_record_record_key unique (check_id, record_id),
    constraint balance_check_record_check_fkey foreign key (owner_id, check_id) references balance_check (owner_id, id)
        on delete cascade,
    constraint balance_check_record_kind_check check (
        (artifact_version is null and version_id is not null and material_id is not null and page is not null
            and passage_ids is not null and material_name is not null and section_path is not null)
        or (artifact_version is not null and version_id is null and material_id is null and page is null
            and passage_ids is null and material_name is null and section_path is null))
);

create table balance_check_value (
    check_id    uuid        not null,
    owner_id    uuid        not null,
    number      integer     not null check (number >= 1),
    name        bytea       not null,
    verdict     varchar(16) not null constraint balance_check_value_verdict_check check (
        verdict in ('within', 'above', 'below')),
    explanation bytea       not null,
    created_at  timestamptz not null,
    constraint balance_check_value_pkey primary key (check_id, number),
    constraint balance_check_value_check_fkey foreign key (owner_id, check_id) references balance_check (owner_id, id)
        on delete cascade
);
