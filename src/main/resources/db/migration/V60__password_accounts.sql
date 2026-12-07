-- Story 8.1 part A (AD-19, AD-20): accounts that sign up with a username, an email address and a password.
-- A password account has no Google id: google_id and google_id_fingerprint become nullable, and the two are null or
-- present together. password_hash is the password's Argon2id hash in its encoded form ($argon2id$v=19$m=...), made by
-- the vault; never the password. An account has a Google id, a password hash or both. The seal appends password_hash
-- only when it is present, so the seals of the existing Google accounts verify unchanged.
-- One password account per email address (its fingerprint, over the lower-case address): the partial unique index
-- leaves the Google accounts out, so a Google account and a password account may share an address until Story 8.2
-- links them. V2's state check already allows 'unconfirmed', the state a password account starts in.
-- account_confirmation is the one live confirmation link of an unconfirmed account: only the link's keyed hash
-- (vault tokenHash, purpose "account-confirmation") is stored, never the link. A new link replaces the old one, and
-- the row goes when the link is used; it goes with its account (ON DELETE CASCADE).
-- account_email_fingerprint_idx serves the sign-up's lookup by address (findByEmailFingerprint), which must also find
-- the Google accounts that the partial unique index leaves out.
-- Rolling back past V60: the previous backend release cannot load an account without a Google id, so first remove the
-- password accounts, with the backend stopped:
--   delete from account where google_id is null;
-- That removes their account rows and confirmation links only. Left behind, owned by no account: each one's starter
-- library rows (its first system and campaign), its data key in the vault and its audit rows (account.confirmed);
-- the account deletion of Story 8.7 is what removes those, so a rollback before it leaves them in place.
-- then: drop table account_confirmation; drop index account_email_fingerprint_idx;
--   drop index account_password_email_fingerprint_key;
--   alter table account drop constraint account_credential_check, drop column password_hash,
--     alter column google_id set not null, alter column google_id_fingerprint set not null;
-- Structure only: no trigger, procedure or row-level security.
alter table account
    alter column google_id drop not null,
    alter column google_id_fingerprint drop not null,
    add column password_hash text,
    add constraint account_credential_check check (
        (google_id is null) = (google_id_fingerprint is null)
        and (google_id is not null or password_hash is not null));

create unique index account_password_email_fingerprint_key on account (email_fingerprint) where google_id is null;

create index account_email_fingerprint_idx on account (email_fingerprint);

create table account_confirmation (
    account_id uuid        primary key references account (id) on delete cascade,
    token_hash bytea       not null unique,
    expires_at timestamptz not null,
    created_at timestamptz not null default now()
);
