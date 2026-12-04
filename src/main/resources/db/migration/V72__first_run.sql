-- Story 10.5: the first-run guidance. first_run says whether the conversation screens show the guidance of a new
-- account: 'open' (shown), 'skipped' (the user pressed "Pular" or opened the sample library) or 'done' (the user pressed
-- "Fazer a primeira pergunta"). Every account that exists when this script runs is 'done', the reserved account included:
-- only an account created by this release starts 'open' (the backend writes it at sign-up and at a first sign-in). It is
-- a preference, as language and theme (V61): the seal does not cover it, a change raises no seal version and is not
-- audited. The check holds the three values the backend accepts.
-- Add-only (README "Rules for changes"): the previous backend release never reads it and its inserts leave the default,
-- so it keeps working.
-- Rolling back past V72, with the backend stopped:
--   alter table account drop constraint account_first_run_check, drop column first_run;
-- Structure only: no trigger, procedure or row-level security.
alter table account
    add column first_run text not null default 'done',
    add constraint account_first_run_check check (first_run in ('open', 'skipped', 'done'));
