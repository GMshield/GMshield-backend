-- Approve all proposals, with a model's advice for each conflict (public contract 1.96.0, internal contract 1.35.0).
-- proposal_advice is the advice asked for one pending proposal that could not be approved as proposed because its
-- system already has its name: at most one per proposal, of the proposal's version when it was asked
-- (proposal_version; an advice of an earlier version is never shown and is replaced by the next one). state is pending
-- until its job of kind 'proposal.advice' ends: ready with the model's suggestion (action rename, merge or reject, one
-- line of reason and, for a rename, the suggested name; for a merge, target_id, a record type or a term of the system,
-- kept by value with no reference: a target removed later makes the advice read as failed), or failed with a code (the
-- job's, or the backend's when the suggestion could not be applied).
-- name and reason are the GM's content, derived from their materials: stored only encrypted through the vault, bound
-- to the entity "proposal_advice", the field ("name", "reason"), the row and the owner; never matched in SQL.
-- A library table: each row carries its owner, filled and filtered by Hibernate @TenantId, and every key and reference
-- includes it, as in V39. An advice goes with its proposal (ON DELETE CASCADE): a decision, a cleared version, a
-- deleted material or system. The service removes it first and cancels its unended job; the cascade is the net.
-- Additive: the previous backend release neither reads nor writes this table and has no handler for the kind
-- 'proposal.advice'. Rolling back past V76: with the backend stopped, cancel every unended job of that kind first:
--   update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
--                  outcome_code = null, updated_at = now()
--    where kind = 'proposal.advice' and state in ('waiting', 'offered', 'running');
-- then, to remove it: drop table proposal_advice;
-- Structure only: no trigger, procedure or row-level security.
create table proposal_advice (
    id               uuid        primary key,
    owner_id         uuid        not null,
    system_id        uuid        not null,
    proposal_id      uuid        not null,
    proposal_version bigint      not null,
    job_id           uuid        not null,
    state            varchar(16) not null,
    code             varchar(64),
    action           varchar(16),
    name             bytea,
    target_id        uuid,
    reason           bytea,
    created_at       timestamptz not null,
    constraint proposal_advice_owner_id_key unique (owner_id, id),
    constraint proposal_advice_owner_proposal_key unique (owner_id, proposal_id),
    constraint proposal_advice_owner_job_key unique (owner_id, job_id),
    constraint proposal_advice_state_check check (state in ('pending', 'ready', 'failed')),
    constraint proposal_advice_code_check check ((state = 'failed') = (code is not null)),
    constraint proposal_advice_action_check check (action in ('rename', 'merge', 'reject')),
    constraint proposal_advice_ready_check check (
        (state = 'ready') = (action is not null) and (state = 'ready') = (reason is not null)),
    constraint proposal_advice_name_check check ((coalesce(action, '') = 'rename') = (name is not null)),
    constraint proposal_advice_target_check check ((coalesce(action, '') = 'merge') = (target_id is not null)),
    constraint proposal_advice_proposal_fkey foreign key (owner_id, system_id, proposal_id)
        references proposal (owner_id, system_id, id) on delete cascade
);

create index proposal_advice_owner_system on proposal_advice (owner_id, system_id);
