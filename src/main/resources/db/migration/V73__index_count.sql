-- Story 10.6 part A (AD-30): the index count. Qdrant is not backed up; a recurring index.count job per owner lists the
-- sources whose index is complete, the worker counts each one's points, and a source short of points is indexed again.
-- index_count_source is the input of one job of kind 'index.count' (job.id): one source it lists, at its position in the
-- job's input (0 to 499: a job lists at most 500), with the word of the module that keeps it ('version' for a material
-- version, 'artifact' for an artifact) and its id, as the worker's points name it in `source`. Like job_output (V8) it
-- belongs to the jobs module, not a library table: every statement names the owner. A row goes when its job is done or
-- failed (the handler deletes it in the transaction that ends the job), or with its job row (an account's deletion
-- deletes the owner's jobs); a cancelled job's rows (Jobs.cancel, cancelAllOfOwner) stay until its job row goes. Ids
-- only: no content, no name.
-- Add-only (README "Rules for changes"): the previous backend release neither reads nor writes it. Rolling back past
-- V73, with the backend stopped, end every 'index.count' job still waiting, offered or running, as Jobs.cancel does
-- (that release has no handler for it), then drop the table:
--   update job set state = 'cancelled', grant_hash = null, claim_renew_at = null, claim_lapses_at = null,
--                  outcome_code = null, updated_at = now()
--    where kind = 'index.count' and state in ('waiting', 'offered', 'running');
--   drop table index_count_source;
-- Structure only: no trigger, procedure or row-level security.
create table index_count_source (
    job_id    uuid        not null references job (id) on delete cascade,
    owner_id  uuid        not null,
    position  smallint    not null check (position between 0 and 499),
    kind      varchar(16) not null check (kind in ('version', 'artifact')),
    source_id uuid        not null,
    primary key (job_id, position),
    constraint index_count_source_job_source_key unique (job_id, source_id)
);
