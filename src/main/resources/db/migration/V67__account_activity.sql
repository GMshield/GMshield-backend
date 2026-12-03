-- Story 9.5: when each account last made a signed-in request, for administrators.
-- One row per account, written at most once a minute. An account has no row until its first request after this script.
-- The row goes with its account. An id and a time only.
--
-- Rolling back the backend past this script needs nothing to run: the earlier release neither reads nor writes the
-- table, and an account it deletes takes its row with it. The times stop meanwhile.
-- To undo the script itself: drop table account_activity;
create table account_activity (
    account_id     uuid        primary key references account (id) on delete cascade,
    last_active_at timestamptz not null
);
