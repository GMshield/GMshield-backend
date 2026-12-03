-- Story 9.3: what the limits of ordinary accounts count, for every account.
-- account_usage_lock is the row that a check of the account's use locks, so two requests at once take turns.
-- account_day_questions holds the questions and drafts asked per day, in Brasília time (America/Sao_Paulo).
-- version_pages marks a version whose pages were counted, once, in the month (its first day, Brasília time) they were
-- counted; it outlives the version, so deleting a material gives no pages back. The versions stored before this script
-- are marked with 0 pages: earlier work is not counted, and a restart or a retry of one of them is not either.
-- The rows of an account go with it. Ids, days and numbers only.
--
-- Rolling back the backend past this script needs nothing to run: nothing it adds is read or written by the earlier
-- release. Versions and questions made meanwhile are not counted, and the rows of an account deleted meanwhile stay;
-- once the backend is on this release again:
-- insert into version_pages (version_id, owner_id, month, pages)
--     select id, owner_id, date_trunc('month', now() at time zone 'America/Sao_Paulo')::date, 0 from material_version
--     on conflict (version_id) do nothing;
-- delete from account_usage_lock where owner_id not in (select id from account);
-- delete from account_day_questions where owner_id not in (select id from account);
-- delete from version_pages where owner_id not in (select id from account);
-- To undo the script itself: drop table version_pages, account_day_questions, account_usage_lock;
create table account_usage_lock (
    owner_id uuid primary key
);

create table account_day_questions (
    owner_id  uuid    not null,
    day       date    not null,
    questions integer not null check (questions >= 0),
    constraint account_day_questions_pkey primary key (owner_id, day)
);

create table version_pages (
    version_id uuid    primary key,
    owner_id   uuid    not null,
    month      date    not null check (extract(day from month) = 1),
    pages      integer not null check (pages >= 0)
);

create index version_pages_owner_month on version_pages (owner_id, month);

insert into version_pages (version_id, owner_id, month, pages)
select id, owner_id, date_trunc('month', now() at time zone 'America/Sao_Paulo')::date, 0
from material_version;
