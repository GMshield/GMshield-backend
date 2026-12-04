-- Story 10.3: the security-incident notices an administrator publishes, one row per notice, with its mailing progress.
-- The two texts (pt-BR and en) are plain text of 1 to 500 characters without line breaks; they are shown to every
-- signed-in account, so they are not encrypted. A notice is never edited: it is withdrawn and another one published.
-- At most one is shown at a time (incident_notice_shown, over the rows not withdrawn).
-- mail_state: none (never asked), sending, finished or stopped (withdrawn while sending). The recipients are fixed when
-- sending starts: the confirmed accounts, active or blocked, with an id up to mail_up_to (ids are UUID version 7, which
-- sort by creation), mail_total of them then. mail_cursor is the last account handled; mail_attempts the failed rounds of
-- the next one; mail_wait_until when the day total has room again. Ids, times, counts and short codes only.
--
-- Rolling back the backend past this script needs nothing to run: the earlier release neither reads nor writes the table,
-- so no notice is shown and no mail is sent. A notice still shown when a release that reads the table runs again is shown
-- again, and its sending goes on from mail_cursor.
-- To undo the script itself: drop table incident_notice;
create table incident_notice (
    id               uuid        primary key,
    text_pt_br       text        not null check (char_length(text_pt_br) between 1 and 500),
    text_en          text        not null check (char_length(text_en) between 1 and 500),
    published_at     timestamptz not null,
    published_by     uuid        not null,
    withdrawn_at     timestamptz,
    withdrawn_by     uuid,
    mail_state       text        not null check (mail_state in ('none', 'sending', 'finished', 'stopped')),
    mail_started_at  timestamptz,
    mail_started_by  uuid,
    mail_up_to       uuid,
    mail_cursor      uuid,
    mail_total       integer     not null default 0 check (mail_total >= 0),
    mail_sent        integer     not null default 0 check (mail_sent >= 0),
    mail_failed      integer     not null default 0 check (mail_failed >= 0),
    mail_attempts    integer     not null default 0 check (mail_attempts >= 0),
    mail_wait_until  timestamptz,
    mail_finished_at timestamptz,
    check ((withdrawn_at is null) = (withdrawn_by is null)),
    check ((mail_state = 'none') = (mail_started_at is null))
);

create unique index incident_notice_shown on incident_notice ((true)) where withdrawn_at is null;
