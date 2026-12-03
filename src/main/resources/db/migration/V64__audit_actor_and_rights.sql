-- Story 9.1: an audit entry says who acted, and the application can no longer change or remove one.
-- actor_id is the account that acted; null is the system or the installation, and every entry from before this script.
-- It is no reference: an entry outlives its accounts.
-- The revoke takes the application's own rights on its table (Flyway runs as the application's database account, which
-- owns the table; an owner's ordinary rights can be revoked like anyone's). Inserting and reading stay. A superuser
-- ignores it, as test mode's account does.
--
-- Rolling back the backend past this script needs nothing: the earlier release only inserts, and leaves actor_id null.
-- To undo the script itself: grant update, delete, truncate on audit_entry to current_user;
-- alter table audit_entry drop column actor_id;
alter table audit_entry add column actor_id uuid;

revoke update, delete, truncate on audit_entry from current_user;
