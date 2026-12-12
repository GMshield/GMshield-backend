# Administration and the audit log

The `audit` module keeps the append-only audit log; the `administration` module is what administrators read and do: the first administrator, the dashboard, the allowlist, blocking, unblocking and deleting accounts, and the rule that administration works only in a session signed in with Google. The restore check, which also lives in `administration`, is in [operations.md](operations.md).

## Audit log

_`audit`_

`AuditLog.append(action, accountId, details)` (the system) and
`appendBy(actorId, action, accountId, details)` (an account) add one row to `audit_entry` (`V3__audit_entry.sql`,
`V64__audit_actor_and_rights.sql`): id, time, action, actor id, account id, trace id and a JSON of details
that may hold only ids, whole numbers, flags and short lower-case codes, so a token, a hash, an
email address, a username or text is refused before any write. There is no update or
delete path, and V64 revokes `update`, `delete` and `truncate` on the table from the application's own database
account (a superuser, as in test mode, ignores that). `actor_id` is null for the system, the installation and every
entry from before V64. What a user does to their own account names that account as the actor. `AuditLog.page` reads
the entries, newest first.

## Administration and the first administrator

_`administration` and `accounts`, public contract 1.78.0, V64_

An administrator is an active account of the tier `allowlisted`, which only `accounts` sets.

- `Accounts.allowlist` does it in one transaction: the tier changes, the account is sealed again at its next version,
  and `account.allowlisted` is appended. Open sessions therefore renew their token.
- `FirstAdministrator` makes the account whose address is `GMSHIELD_FIRST_ADMINISTRATOR` (whatever its case) an
  administrator, with no actor and the detail `source: installation`. It looks at start and whenever an account
  becomes active or changes address, and only while no account is allowlisted (a lock lets two starts grant once).
  Several accounts with that address: none is chosen and a log line says so. The address is never logged, and a
  failure is logged without failing the sign-in or the start.
- `GET /api/v1/administration/audit` reads the log: `action`, `account` (the username of the account concerned, not
  of the actor), `limit` (1 to 50, default 20) and `offset`. `AdministratorFilter` answers every
  `/api/v1/administration/**` with `session.required` (401) without a session, and to a user who is not an
  administrator with the same `request.not_found` (404) as an unknown address. Usernames are looked up when read, so
  a deleted account has none. `GET /api/v1/me` says `administrator`, and only in a session signed in with
  Google (see "Administration only in a session signed in with Google" below).
- Rolling back the backend needs nothing (V64 only adds a nullable column). Deploy the backend before the frontend.

## The administration dashboard

_`administration`, public contract 1.81.0, V67_

Two read-only routes for
administrators, behind `AdministratorFilter`, never cached. They answer ids, usernames, words and numbers only.

- `GET /api/v1/administration/accounts` lists every account, newest first: `account` (exact username, any case), `tier`,
  `state`, `limit` (1 to 50) and `offset`. A deleting account has no username. A row whose seal fails stays in the list
  without username, tier and state (`account.list_unreadable`); the tier and state filters read the stored words.
- **Last activity** is `account_activity`: a sign-in, and the calls that write a session's `lastSeenAt`, store it, at
  most once a minute per account. A failed write is logged (`account.activity_not_stored`) and the request goes on.
- **Use.** `limits.service.UsageFigures` reads the stored bytes as each owner in turn, the questions of this month
  (Brasília) and the AI cost of this month (UTC). Costs are whole nano-dollars in a string.
- `GET /api/v1/administration/server` answers the ingestion jobs (`JobCounts`: waiting with those offered, running,
  failed in the last 7 days), the disk of the file store with the percent of the full-disk rule, the memory of the
  whole server (`/proc/meminfo`) and the installation's AI cost this month. A disk or memory that cannot be read is
  null (`server.figure_unreadable`).
- Rolling back: see V67.

## Managing the allowlist

_`administration` and `accounts`, public contract 1.82.0_

`PUT` and `DELETE /api/v1/administration/allowlist/{accountId}` add and remove an account (204, never cached).

- `accounts.service.Allowlist` does each in one transaction under the lock of tier changes: the actor is checked again
  (no longer an administrator: `request.not_found`), the tier changes, the account is sealed again at its next version,
  and `account.allowlisted` or `account.allowlist_removed` is appended with the actor and `sealVersion`. Any failure
  changes nothing. The account's sessions are not ended: they renew, then carry on with the new tier.
- Added: an active, confirmed account. Removed: any allowlisted account that is not being deleted, blocked included, and
  oneself. Otherwise, or when the account changed meanwhile: `request.account_not_eligible` (409). An account already as
  asked: 204, with nothing written.
- The last administrator stays: `request.last_administrator` (409). Only active, confirmed allowlisted accounts whose
  seal holds count. Deleting one's own account is refused the same way.
- Rolling back the backend needs nothing (no migration). Deploy the backend before the frontend.

## Blocking, unblocking and deleting an account

_`administration` and `accounts`, public contract 1.83.0_

`PUT` and `DELETE /api/v1/administration/blocks/{accountId}` block and unblock;
`DELETE /api/v1/administration/accounts/{accountId}` deletes (204, never cached).

- `AccountBlocks` and `AccountDeletion.deleteBy` each work in one transaction under the lock of tier changes: the actor is
  checked again, the state changes, the account is sealed at its next version, and `account.blocked`, `account.unblocked`
  or `account.deletion_requested` is appended with the actor and `sealVersion`. Any failure changes nothing.
- A block takes an `active` account and has no end date. After the commit its sessions end; if Redis fails then, the state
  refuses them anyway. An unblock takes a `blocked` account and ends its sessions both before and after the commit: if
  Redis is out of reach, the account stays blocked, so no session from before comes back. Neither touches the library,
  the jobs or the models.
- A deletion takes an `active`, `unconfirmed` or `blocked` account through the account deletion process ([data-export-and-deletion.md](data-export-and-deletion.md#delete-my-account)). It needs the
  administrator's own sign-in within `GMSHIELD_REAUTHENTICATION_WITHIN` (`session.reauthentication_required`, 403).
- An allowlisted account is neither blocked nor deleted: `request.account_allowlisted` (409); it may be unblocked. Any
  other state, or an account changed meanwhile: `request.account_not_eligible` (409). Already as asked: 204, nothing
  written.
- `DELETE /api/v1/account` takes the same lock and refuses the last administrator: `request.last_administrator` (409).
  The ledger's replay is not guarded.
- Rolling back: the frontend first (it requires contract 1.83.0), then the backend (no migration). Blocked accounts then
  stay blocked, with no route to unblock them, until this backend is deployed again. Deploy the backend before the
  frontend.

## Administration only in a session signed in with Google

_`accounts`, `administration`, public contract 1.91.0_

Password sign-in is one factor. Google sign-in can carry a second, Google's two-step sign-in on
the administrator's Google account: a setting of that Google account, which the backend cannot see or check. So an
account on the allowlist administers only in a session started with Google; in a session started with a password it
is an ordinary account. This is the cheapest step: passkeys or TOTP, checked by the backend itself, remain the proper
fix. Who can be put on the allowlist, and how, is unchanged.

- **The method.** Every session records how it was signed in (`accounts.data.SignInMethod`), in its Redis record as
  `signInMethod`: `google` for a Google sign-in (a returning account, a first sign-in's username step, a link to the
  password account at the address), `password` for a password sign-in, a password recovery and a sign-up
  confirmation. A password change starts its new session with the method of the session that asked for it; a renewal
  keeps it. A session stored before this release has none and counts as `password` (as does any value this version
  does not write): it fails closed. `session.started` logs the method.
- **The routes.** `AdministratorFilter` reads the account and the method together (`Sessions.signedIn`): an
  administrator in a `password` session gets the same `request.not_found` (404) as any other account, and the refusal
  is logged as `administration.refused` with the reason `sign_in_method` and the account id only.
  `AdministratorChecks.actorUnderLock` is unchanged: the filter has already checked the method.
- **`GET /api/v1/me`.** `administrator` is true only for an administrator in a `google` session; the required
  `administrationNeedsGoogle` is true for an administrator in any other session, so the frontend can say "Para
  administrar, entre com o Google." where the link would be.
- **The address of an administrator stays.** `POST /api/v1/account/email` answers an administrator
  `request.account_allowlisted` (409), logged as `email_change.request_refused` with the reason `administrator`.
  Otherwise its password alone could move it to a Google address, where a Google sign-in would link that identity
  and administer. To change it, take the account off the allowlist first.
- **The last administrator.** The allowlist's and a deletion's "last administrator" check
  (`AdministratorChecks.anotherAdministrator`) counts only administrators with a Google identity linked: an
  administrator never leaves only ones who cannot administer.
- **The first administrator.** When the account at `GMSHIELD_FIRST_ADMINISTRATOR` has no Google identity linked,
  `first_administrator.no_google` is logged as a warning (account id only) at each try: the grant, every later start,
  and every sign-up confirmation, recovery, Google link and address change at that address. It joins the allowlist
  all the same, and administers once Google is linked: a Google sign-in at the account's address links it only when
  Google hosts that address. So the first administrator's address must be one Google hosts (Gmail, or a Google
  Workspace domain), or that account can never administer.
- **The owner's steps.** Turn on two-step sign-in on the Google account of the administrator; make sure the
  administrator account has Google linked (sign in once with Google at its address: no `first_administrator.no_google`
  line at the next start); after the release, sign in again with Google: every session from before counts as
  `password`.
- Deploy order: the backend, then the frontend (it requires contract 1.91.0). Rolling back: the frontend first (an
  earlier frontend works with 1.91.0), then the backend, which ignores `signInMethod` in the sessions it reads and gives
  administration back to password sessions. A session the earlier backend renews loses its method, so after rolling
  forward again administrators sign in again with Google.
