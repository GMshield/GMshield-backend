-- Story 8.6 part B (LGPD's right to data portability): the export of an account's data, one ZIP archive prepared in the
-- background and stored as encrypted 4 MiB pieces in the file store (FileStore, under the owner and file_id).
-- data_export: at most one per account (data_export_owner_key). state is 'preparing' (file_id names the partial
-- archive of the pass under way, null before it starts; a pass after a restart removes it and starts over), 'ready'
-- (file_id, size_bytes and piece_count name the finished archive, ready_at when it finished) or 'failed' (no file
-- kept). language is the account's language when it was asked for (pt-BR or en): the README's language. expires_at is
-- requested_at + 24 h: the sweep then removes the file and the row, and one complete download removes them before.
-- It is not a library table: it holds ids, a state, sizes and times only, no content, and the sweep reads it across
-- owners (preparing ones, expired ones) and then works as each owner.
-- Add-only (README "Rules for changes"): the previous backend release never reads it. Rolling back past V62, with the
-- backend stopped: drop table data_export; (each export's file then stays in the file store under its owner until
-- removed by hand; an export lives 24 hours at most).
-- Structure only: no trigger, procedure or row-level security.
create table data_export (
    id           uuid        primary key,
    owner_id     uuid        not null,
    state        varchar(16) not null check (state in ('preparing', 'ready', 'failed')),
    language     varchar(8)  not null check (language in ('pt-BR', 'en')),
    file_id      uuid,
    size_bytes   bigint      check (size_bytes is null or size_bytes >= 0),
    piece_count  integer     check (piece_count is null or piece_count >= 0),
    requested_at timestamptz not null,
    ready_at     timestamptz,
    expires_at   timestamptz not null,
    constraint data_export_owner_key unique (owner_id),
    constraint data_export_ready_check check (state <> 'ready'
        or (file_id is not null and size_bytes is not null and piece_count is not null and ready_at is not null))
);

-- What the sweep looks at: the exports still preparing, and those past their time.
create index data_export_preparing on data_export (requested_at, id) where state = 'preparing';
create index data_export_expires on data_export (expires_at, id);
