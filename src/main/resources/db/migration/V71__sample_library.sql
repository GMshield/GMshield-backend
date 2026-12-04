-- Story 10.4: the sample library. One reserved account (tier 'reserved') owns a system that holds the D&D SRD 5.2.1;
-- any signed-in user reads it through a sample system and campaign of their own (sample = true), whose system tier the
-- scope module fills with the reserved system's ready sources, read under the reserved owner.
--
-- account: the tier 'reserved' is the only one that may have neither a Google id nor a password hash, and it never has
-- either; at most one account has it (account_one_reserved). The sign-in, recovery and sign-up paths never reach it
-- (the backend leaves it out of every look-up by address), it is never an administrator, and the lists, the allowlist and
-- the incident mail leave it out.
-- system and campaign: sample marks a user's stand-in system and campaign of the sample library; an owner has at most one
-- of each that is not being deleted (system_one_sample, campaign_one_sample).
-- sample_library is the one row that names the reserved owner and its system; sample_library_file one row per file the
-- setup took in (by the keyed fingerprint of its SHA-256), naming its material: the mark that accepts its version and
-- approves its proposals when it reaches review. Ids, keyed fingerprints and times only: neither table is an owner's
-- library, so neither has a tenant column.
--
-- Rolling back the backend past this script: the earlier release neither reads the new columns nor the new tables, and
-- cannot load the reserved account (its tier is unknown there), which nobody signs in as. But its account list and its
-- incident-notice recipients have no tier filter: they would list the reserved account and mail the incident notice to
-- its .invalid address. Before rolling back, run: delete from sample_library_file; delete from sample_library;
--   delete from account where tier = 'reserved';
-- (the setup, run again on this release, creates them again).
-- To undo the script itself: drop table sample_library_file; drop table sample_library;
--   drop index campaign_one_sample; drop index system_one_sample;
--   alter table campaign drop column sample; alter table system drop column sample;
--   delete from account where tier = 'reserved'; drop index account_one_reserved;
--   drop index account_password_email_fingerprint_key;
--   create unique index account_password_email_fingerprint_key on account (email_fingerprint) where google_id is null;
--   alter table account drop constraint account_credential_check, add constraint account_credential_check check (
--     (google_id is null) = (google_id_fingerprint is null) and (google_id is not null or password_hash is not null));
-- Structure only: no trigger, procedure or row-level security.
alter table account
    drop constraint account_credential_check,
    add constraint account_credential_check check (
        (google_id is null) = (google_id_fingerprint is null)
        and (tier <> 'reserved' or (google_id is null and password_hash is null))
        and (tier = 'reserved' or google_id is not null or password_hash is not null));

create unique index account_one_reserved on account (tier) where tier = 'reserved';

-- A sign-up at the reserved account's address is a sign-up at an unknown address: the one password account per address
-- leaves the reserved account out.
drop index account_password_email_fingerprint_key;
create unique index account_password_email_fingerprint_key on account (email_fingerprint)
    where google_id is null and tier <> 'reserved';

alter table system add column sample boolean not null default false;
alter table campaign add column sample boolean not null default false;

create unique index system_one_sample on system (owner_id) where sample and state = 'ready';
create unique index campaign_one_sample on campaign (owner_id) where sample and state = 'ready';

create table sample_library (
    id         smallint    primary key default 1 check (id = 1),
    owner_id   uuid        not null,
    system_id  uuid        not null,
    created_at timestamptz not null default now()
);

create table sample_library_file (
    fingerprint bytea       primary key,
    material_id uuid        not null unique,
    created_at  timestamptz not null default now()
);
