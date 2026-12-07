-- Story 9.8: the automatic block an account is under, one row per account, with the time it ends.
-- events holds the last events that led to it, oldest first: their time in epoch milliseconds and, for a refused limit,
-- its name. seal_version is the account's when it was blocked, and the row has its own seal over every value: a row whose
-- seal fails, or whose version is no longer the account's, never ends a block. Ids, times, numbers and short codes only.
-- The row goes with its account, and when the block ends, is lifted or is made permanent.
--
-- Rolling back the backend past this script needs nothing to run: the earlier release neither reads nor writes the table,
-- and an account blocked automatically is a plain blocked account to it, with no end; an administrator can unblock it. A
-- row it leaves behind has an older seal version, so it ends no later block.
-- To undo the script itself: drop table account_block;
create table account_block (
    account_id   uuid        primary key references account (id) on delete cascade,
    kind         text        not null check (kind in ('limit', 'upload', 'rate')),
    event_count  bigint      not null check (event_count > 0),
    events       text        not null,
    started_at   timestamptz not null,
    ends_at      timestamptz not null,
    seal_version integer     not null,
    seal         bytea       not null
);

create index account_block_ends_at on account_block (ends_at);
