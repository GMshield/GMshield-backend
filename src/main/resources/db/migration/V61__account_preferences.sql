-- Story 8.4 part A: the interface language and theme an account chose, stored so they follow it to another browser.
-- Both start null ("not chosen yet"): a null leaves the browser's own cookie alone at sign-in. They are preferences,
-- not credentials: the seal does not cover them, a change raises no seal version and is not audited. The checks hold
-- the values the frontend offers (languages pt-BR and en; themes illustrated, dark and light).
-- Add-only (README "Rules for changes"): the previous backend release never reads them, so it keeps working.
-- Rolling back past V61, with the backend stopped:
--   alter table account drop constraint account_language_check, drop constraint account_theme_check,
--     drop column language, drop column theme;
-- Structure only: no trigger, procedure or row-level security.
alter table account
    add column language text,
    add column theme text,
    add constraint account_language_check check (language is null or language in ('pt-BR', 'en')),
    add constraint account_theme_check check (theme is null or theme in ('illustrated', 'dark', 'light'));
