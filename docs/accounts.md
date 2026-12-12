# Accounts, sign-in and sessions

The `accounts` module owns everything about who a person is: sign-in with Google, sign-up and sign-in with a password, address confirmation, password recovery, the Account page, the guard that slows down guessing and mail abuse, sessions, the terms of use, security-incident notices and the first-run guidance. This file gives each flow's routes, rules, error codes, log lines, limits and rollback notes. Account export and deletion are in [data-export-and-deletion.md](data-export-and-deletion.md); what administrators do to accounts is in [administration.md](administration.md).

## Sign-in with Google

_`accounts`, AD-8, AD-20_

The backend alone calls Google, with the OIDC
code flow (scopes `openid email`, PKCE S256, state and nonce). Routes, all `no-store`:

- `POST /api/v1/sign-in/google` issues an attempt token (10 minutes) and the authorization URL.
  Redis keeps the attempt under `gmshield:sign-in:<hex of vault.tokenHash("sign-in", token)>`,
  600 s. The state, the nonce and the PKCE verifier are `tokenHash` of the token under the
  purposes `sign-in-state`, `sign-in-nonce` and `sign-in-pkce`, so Redis holds nothing that
  completes a sign-in.
- `POST /api/v1/sign-in/google/callback` (`attemptToken`, `state`, `code`, `error`, relayed by the
  frontend) takes the attempt out of Redis in one step (`GETDEL`). No attempt, a wrong state, an
  expired or reused attempt: `request.sign_in_expired` (400). Google's `error`, a failed exchange
  or an unacceptable ID token: `request.sign_in_refused` (400). Nothing is created either way. The
  ID token comes straight from Google's token endpoint over TLS, so its signature is not checked
  (OIDC Core 3.1.3.7, item 6); `iss`, `aud` (and `azp`), `exp`, `nonce` and `email_verified=true`
  are. A known Google id gets a session (`signed_in`); a changed email address is updated, the
  seal version rises and the account is sealed again. An unknown one is encrypted for a newly
  minted account id and kept in the attempt (`username_required`).
- `POST /api/v1/sign-in/complete` (`attemptToken`, `username`, `termsAccepted`, `termsVersion`) creates the
  account and a session. Usernames: 3 to 24 of `A-Z a-z 0-9 _ . -`, unique whatever the case
  (`request.username_invalid` 400 with `min` and `max`, `request.username_taken` 409, kept by a
  unique index on the fingerprint of the NFC lower-case form), shown as typed. Unticked terms:
  `request.terms_required` (400); ticked for an older text: `request.terms_outdated` (409). The attempt
  stays for another try.
- `GET /api/v1/me`, `POST /api/v1/session/renewal` and `DELETE /api/v1/session` read the session
  token from `X-Session-Token` (never a cookie). No session, an ended one or an account that is not
  active: `session.required` (401). Sign-out deletes the session and its entry in the account's set;
  it answers 204 whether or not the session existed. `GET /api/v1/me` answers `Me{id, username, ...}`: the
  browser keys this account's pending rolls with the id (contract 1.60.0).
- The table `account` (`V2__account.sql`) stores only the username, the email address and the
  Google id, each encrypted with `Binding("account", field, id, id)` and fingerprinted, plus tier
  (`ordinary`), state (`active`), `confirmed`, `terms_version`, `terms_accepted_at`,
  `seal_version` and `seal`. The seal covers the id, tier, state, the Google-id, username and email
  fingerprints, `confirmed` and `seal_version`, and is checked on every load: a mismatch is
  `integrity.failed` (500) and grants nothing.
- Test mode: a stand-in replaces Google. Its authorization URL is the frontend's own callback,
  relative (`/auth/google/callback?state=<real state>&code=stand-in.1.gm@example.test`); any code
  `stand-in.<sub>.<email>` gives that identity, any other is refused.

## Sign up with a password and confirm the address

_`accounts`, public contracts 1.68.0 and 1.69.0_

Only while
the switch `GMSHIELD_PASSWORD_SIGN_UP` is on (off by default outside test mode, on in test mode); otherwise the
sign-up, the resend and the confirmation answer `request.sign_up_closed` (404), checked first. Routes, all `no-store`, under the service
credential and outside the session filter:

- `GET /api/v1/sign-up` answers `{open}`.
- `POST /api/v1/sign-up` (`username`, `email`, `password`, `termsAccepted`, `termsVersion`, `language`) refuses inline, in this
  order: `request.username_invalid`, `request.email_invalid` (see below),
  `request.password_too_short` (`min` 12) or `request.password_too_long` (`max` 128), both counted in code points
  after NFC, `request.password_too_simple` (`missing`: the kinds lacking among `uppercase`, `digit` and `special`, in
  that order), `request.password_breached`, `request.terms_required`, `request.terms_outdated` (409), then `request.username_taken` (409) whatever the
  address, unless the username is held by the unconfirmed account at the typed address. Otherwise it answers the
  same 202 whatever the address, with the body `{pending}` (see "Enviar de novo" below): a new address gets an `unconfirmed` account and
  a confirmation mail; the address of an unconfirmed account makes that account take the typed username and
  password (sealed again at the next seal version) and the terms just accepted, its old link stops working and a fresh link is mailed, so the
  owner of the address, not whoever signed up first, chooses what the link confirms, and the same form sent again
  after a failed mail lands here; the address of any other account gets a mail that says the account exists and
  whether it signs in with Google or a password, and nothing is created. The answer is the same, but its time is
  not: a new address also runs a transaction and creates the account, and sending the mail after the
  answer (see "Mail" below) does not make the timing equal; equal answer times are not promised. A mail that cannot be
  sent changes nothing in the answer: still 202 with `pending`, and `mail.failed` is the record. A sign-up whose
  address's accounts keep changing under it (the same form sent at once twice over) is `server.unavailable` (503,
  `sign_up.refused` with reason `account_changed`). Lines `sign_up.answered`
  (`accountId`, `outcome` `created`, `address_unconfirmed` or `address_exists`, and `created_held` or
  `held` when the guard holds the mail) and `sign_up.refused` carry ids and
  codes only. The address must be one plain addr-spec in printable ASCII: atext runs
  split by single dots (none leading or trailing), and a domain of letter, digit and hyphen labels with a dot; the same stripped text is fingerprinted and mailed.
- "Enviar de novo" (public contract 1.69.0): every 202 of `POST /api/v1/sign-up` carries `pending`, 32 random bytes in
  Base64url. Redis keeps `gmshield:sign-up:pending:<hex of vault.tokenHash("sign-up-pending", pending)>` →
  `{"accountId": "…", "sealVersion": n}` (the account's seal version when the sign-up was answered) for 1 hour
  (`SignUpPendingStore`): never an address, a username or a link. A refused sign-up
  (4xx, 503) has none. `POST /api/v1/sign-up/resend` (`{pending, language?}`) answers 202 with no body, the same
  whatever the account, decided on the account as read inside the transaction that writes the link: an unconfirmed
  account at the pending's seal version gets a fresh link (24 hours) that replaces the old one, mailed with the
  account's username; any other account that is not unconfirmed (one confirmed meanwhile included) gets the "account
  exists" mail again and no link. A malformed, unknown or expired pending, an account that is gone, or an unconfirmed
  account retaken by a later sign-up since (another seal version, so an earlier signer cannot keep replacing the
  owner's newest link) is `request.pending_invalid` (400); a mail that cannot be sent
  gets the same 202 (`mail.failed` is the record). The resend only reads the key, so the pending keeps its time to live. Mails are in the
  request's language (pt-BR by default). Lines `sign_up.resent` (`accountId`, `outcome` `link_replaced`,
  `address_exists` or, `held`) and `sign_up.resend_refused` (`reason`: `malformed`, `unknown`, `account_gone`, `superseded`) carry ids and codes only. Only the frontend reads
  `pending`, from a `__Host-` cookie; [the guard](#slow-down-guessing-and-message-abuse) limits its mails.
- Breach check (a local list): `accounts/breached-passwords.txt.gz`, the first 100,000 distinct passwords of 12
  to 128 code points of SecLists' `xato-net-10-million-passwords.txt` (MIT; source and license in
  `src/main/resources/accounts/NOTICE`), compared without case, read at the first sign-up. No outbound call.
- Composition (2026-12-11, public contract 1.95.0): the owner asked for an uppercase letter, a number and a special
  character. `PasswordRules` checks them on the NFC form after the length and before the breach list: uppercase is
  Unicode `Uppercase` (`Character.isUpperCase`), a number is `Nd` (`Character.isDigit`), special is any code point
  that is neither a letter nor an `Nd` digit, spaces included. One refusal, `request.password_too_simple` (400),
  lists every kind lacking in `params.missing` (`uppercase`, `digit`, `special`, in that order). The rules apply
  where a password is set (sign-up, reset, change); sign-in and the current-password check compare only, so
  existing accounts keep their passwords. The frontend's checklist mirrors these definitions. Deploy order: the
  backend first, then the frontend (which requires 1.95.0).
- Passwords are hashed by `Vault.hashPassword`: Argon2id from spring-security-crypto (Bouncy Castle), 19 MiB, 2
  passes, 1 lane, a 16-byte salt and a 32-byte hash, stored in its encoded form (`$argon2id$v=19$m=19456,t=2,p=1$…`).
- A link is 32 random bytes; only `vault.tokenHash("account-confirmation", token)` is stored, in
  `account_confirmation` (one row per account, 24 hours; a new link replaces the old one). The frontend's
  `GET /confirm?token=` changes nothing: it asks for the password chosen at sign-up, and its same-origin Server
  Action calls `POST /api/v1/sign-up/confirm` (`{token, password}`). The backend checks the link, then the password
  against the account's hash: a wrong one is `request.password_wrong` (400) and the link stays usable (the link's
  32 random bytes are the protection; the guard does not count these tries). The right one, as that owner and in one transaction, takes the link out, makes the account
  `active` with `confirmed=true` at the next seal version and appends `account.confirmed` (`{sealVersion}`); a
  session then starts (`SessionGrant`). A malformed, unknown, expired or used link, or an account that is no longer
  unconfirmed, is `request.confirmation_invalid` (400).
- `V60__password_accounts.sql`: `google_id` and `google_id_fingerprint` nullable (both or neither), `password_hash`,
  an account has one or both, a partial unique index on `email_fingerprint` where `google_id is null` (one password
  account per address; a Google account may share it, and a later Google sign-in is linked instead, see [Google sign-in reaches the password account at the same address](#google-sign-in-reaches-the-password-account-at-the-same-address)), a plain index on `email_fingerprint` for the
  lookup by address, and `account_confirmation`. The seal seals no
  Google id as an empty fingerprint and appends `password_hash` only when there is one, so the Google accounts'
  seals verify unchanged.
- Mail (`Mailer`): sent after the answer. `Mailer.send` only queues and never throws; one background sender
  (`QueuedMailer`, a single virtual thread) sends the mails in order through Gmail's SMTP (`SmtpMailer`) at
  `smtp.gmail.com:587` with STARTTLS required and 10 s timeouts, from `GMshield <resenhasecretarpg@gmail.com>`
  (`gmshield.mail.from-name`), authenticated with `GMSHIELD_MAIL_APP_PASSWORD`. A request answers the same whether
  the mail is later sent or not: `mail.sent` or `mail.failed` (`kind` and the failure class only, never the address
  or the text) is the record. The queue holds at most 500 waiting mails (behind the guard: notices may pass the day total, and a mail the guard counted may still be dropped here); one more is
  refused and logged as `mail.dropped` (`kind`). On shutdown the queue gets 20 s to drain; what is left, the mail
  being sent included, is logged as `mail.dropped` (`count`). The queue is in memory: a link mail lost to a crash,
  a shutdown or a full queue can be asked for again ("Enviar de novo", which also resends "account exists", or a new
  recovery or email-change request), but a notice of a change already made (password changed, email changed,
  Google linked) is not sent again. Sending after the answer keeps Gmail out of the request; it does not promise equal answer times. Every mail is multipart in the request's language: the plain text (templates in
  `src/main/resources/accounts/mail/<name>.<pt-BR|en>.txt`, each link on its own line, links at `GMSHIELD_PUBLIC_URL`)
  and an HTML version in one shared layout (`layout.html`: the light theme, a white card of at most 560 px, a
  "GMshield" text header, the same paragraphs with the username and link HTML-escaped, the link as one black pill
  button (fill and padding on its table cell, with a 1 px `#4D4D4D` border) from `buttons.<pt-BR|en>.properties` with "Se o botão não funcionar, copie este endereço:" and the link as
  text under it, and the signature; a hidden preheader holds the first paragraph after the greeting; inline styles and tables only, no remote images, scripts or tracking). The
  email-change-taken and email-changed mails have no button. The SMTP sender is built by `MailConfiguration` and is
  no bean, and `management.health.mail.enabled` is false, so health never reaches Gmail.
  Test mode: the queue runs inline, so `MailStandIn` holds the mail (plain text and HTML) when the answer arrives;
  it keeps the newest 200 mails in memory, read through `GET
  /api/v1/test-mode/mail/latest?to=<address>` (`{kind, to, subject, text, link}`, `link` the path
  `/confirm?token=…` or, `/reset-password?token=…`), which exists only under the test-mode profile and is left out of both OpenAPI documents.
- The switch stays off in production until the frontend's `GMSHIELD_CLIENT_ADDRESS_HEADER` is set: without the
  per-address counters of [the guard](#slow-down-guessing-and-message-abuse), which need that header, a visitor can flood an inbox, hold
  usernames with unconfirmed accounts, spend the server's Argon2 time, and, knowing an address that is still pending,
  sign up to it again and again so each new link and password replaces the last and its owner never confirms.
  `GMSHIELD_PASSWORD_SIGN_UP` set but empty is off.
- Not part of sign-up: removing stale unconfirmed accounts. Password sign-in, Google linking, recovery, the guard
  and the stored language and theme (the Account page) have their own sections below.

## Sign in with a password

_`accounts`, public contract 1.70.0_

Only while
`GMSHIELD_PASSWORD_SIGN_UP` is on; otherwise `request.sign_up_closed` (404), checked first. `POST
/api/v1/sign-in/password` (`{login, password, language?}`, `no-store`, under the service credential) is
`PasswordSignIn`:

- The `login` is stripped. One with "@" is an address, looked up by the email fingerprint, so case does not matter. Any
  other login is a username (the fingerprint of its unique form, `account.username_fingerprint`). Only an account
  with a password hash can match.
- An unknown login, a wrong password, an account without a password (Google only) or a `deleting` account:
  `request.credentials_wrong` (400), one body for all. Exactly one Argon2 verify runs either way: a login that names
  no password account is checked against a dummy hash made once at start from a random password, and the verify runs
  before the seal is checked, so a wrong password never meets the seal. A password over
  512 UTF-16 units (4 × 128) gets the same answer without Argon2.
- The right password of an `active` account: 200 `{outcome: "signed_in", session: SessionGrant}`, an ordinary
  session ([Sessions that rotate and end](#sessions-that-rotate-and-end): rotation, 24 h idle, 7 days). Of an `unconfirmed` account: 200 `{outcome: "unconfirmed", pending}`,
  the pending of sign-up, which `POST /api/v1/sign-up/resend` takes. Of a `blocked` account:
  `request.account_blocked` (403). Blocked and unconfirmed are told only after the right password.
- A Google sign-in of a `blocked` account is `request.account_blocked` (403) as well; a `deleting` one stays
  `request.sign_in_refused`.
- Lines `sign_in.password` (`accountId`, and `outcome` `unconfirmed`) and `sign_in.refused` (`method` `password`,
  `reason`, and `accountId` only once the password was right) carry ids and codes only. [the guard](#slow-down-guessing-and-message-abuse)
  goes in front of it.
- A Google sign-in that reaches an unconfirmed account is refused with `request.account_unconfirmed` (403), which
  the frontend shows.

## Google sign-in reaches the password account at the same address

_`accounts`, public contract 1.70.0_

So one person has one account (FR-2). In `POST /api/v1/sign-in/google/callback`, a known Google id is
looked up first, as before. Otherwise the callback reads the rows at the email fingerprint of Google's verified
address and keeps the one with a password hash and no Google id whose decrypted address equals Google's, ignoring
case (`Accounts.passwordAccountAt`). With none (no account, or only accounts with another Google id), the username
step follows as before. Otherwise, by that account's state and by whether Google hosts the address:

- Google proves who owns an address only when it hosts it: a Gmail address (`@gmail.com`, ignoring case), or a
  verified address whose ID token carries the Workspace claim `hd` (`GoogleIdentity.googleHosted`). The test-mode
  stand-in treats Gmail addresses as hosted, and a code ending in `.hd` (`stand-in.<sub>.<email>.hd`) as Workspace.
- `blocked`: `request.account_blocked` (403), and nothing changes, so a new Google account cannot get around a block;
  `deleting`: `request.sign_in_refused` (400).
- `active` or `unconfirmed` at an address Google does not host: `request.address_in_use` (409). Nothing is linked,
  created or changed, and the attempt is used up (no username step follows).
- `active`, hosted: as that account and in one transaction, `Accounts.linkGoogle` sets the Google id and its
  fingerprint at the next seal version (a compare-and-set, `AccountStore.updateGoogle`) and `account.google_linked`
  (`{sealVersion}`) is audited. The account keeps its password, username and library; its other sessions must renew
  (`session.renewal_required`), as after an address change.
- `unconfirmed`, hosted (Google wins): the same transaction also makes it `active` and confirmed, removes its
  password hash and its confirmation link, and audits `account.confirmed` as well. It keeps its username and
  library; the earlier signer's password and link stop working.
- Another change first (a stale seal version) or the Google id taken meanwhile (`GOOGLE_ID_TAKEN`, also on the
  unique index's violation): `request.sign_in_expired` (400), nothing written; a new attempt then finds the account.
- After the commit, in this order: the line `sign_in.google_linked`; the notice to the account's address, in the
  callback's optional `language` (pt-BR when absent; a tag not offered is ignored, never refused), kind
  `google_linked`: "Sua conta agora também entra com Google" / "Your account now also signs in with Google"
  (`google-linked.<language>.txt`) for an active account, or "Sua conta agora entra com Google" / "Your account now
  signs in with Google" (`google-took-unconfirmed.<language>.txt`: Google only) for an
  unconfirmed one (it does not promise that recovery can set a password). Both ask the owner to reply
  when it was not them. The notice goes after the answer (see "Mail" under sign-up above); one that cannot be sent undoes nothing
  (`mail.failed`, kind `google_linked`). Then the address
  Google spelled replaces the stored one when it differs (as for a returning Google account), and a session starts
  (`signed_in`).
- The "account exists" mail of sign-up tells an account with both a Google id and a password that it signs in with
  Google or its password (`account-exists-both.<language>.txt`).
- Lines `sign_in.google_linked` and `account.google_linked` (`accountId`, `outcome` `linked` or
  `unconfirmed_taken`), `account.google_link_refused` and `sign_in.refused` (`reason`, `address_not_hosted` among
  them) carry ids and codes only; no address, Google id or token reaches a line or an audit entry. A linked account
  has both a Google id and a password hash, which V60 already allows and seals (the hash appended after the
  Google-id fingerprint).

## Recover a forgotten password

_`accounts`, public contract 1.71.0_

Only while
`GMSHIELD_PASSWORD_SIGN_UP` is on, like sign-up; otherwise every route answers `request.sign_up_closed` (404), checked
first. `PasswordRecovery` behind `PasswordRecoveryController`; every answer `no-store`, under the service credential:

- `POST /api/v1/password-recovery` (`{email, language?}`): a `language` other than `pt-BR` or `en` is
  `request.invalid` (400); an address sign-up would refuse is `request.email_invalid` (400). Any other gets 202 with no body, whatever happens next. Among the accounts at the address's fingerprint
  whose decrypted address equals it ignoring case: an `active` or `unconfirmed` account with a password hash (with or
  without a Google id) gets the recovery mail (`recovery.<language>.txt`, kind `recovery`, the link
  `/reset-password?token=…` at the public URL); otherwise an `active` account without a password (Google only) gets
  "Sua conta no GMshield entra com Google" (`recovery-google.<language>.txt`, kind `recovery_google`, no link, no
  password set). An unknown address, a `blocked` or a `deleting` account gets no mail. The mail goes after the
  answer (the mail queue, Mail in 8.1), so one that cannot be sent still answers 202 (`mail.failed`). The answer
  time still differs a little: an address with an account also writes a link.
- The link is 32 random bytes in Base64url. Redis keeps only `gmshield:recovery:<hex of
  vault.tokenHash("password-recovery", token)>` → `{"accountId": "…", "sealVersion": n}` for 30 minutes
  (`RecoveryStore`); a second request makes a second link, and both work until one is used.
- `POST /api/v1/password-recovery/check` (`{token}`): 204 when the link can be used, `request.recovery_invalid` (400)
  when it is malformed, unknown, expired, used, its account is no longer active or unconfirmed with a password, or the
  account's seal version moved since the link was made (any change of the account, a reset among them, kills every
  older link). It changes nothing.
- `POST /api/v1/password-recovery/reset` (`{token, password}`): a token that is not 43 characters of Base64url is
  `request.recovery_invalid` at once; then the 8.1 password rules (`request.password_too_short`,
  `request.password_too_long`, `request.password_too_simple`, `request.password_breached`), which leave the link usable; then the link check above,
  then Argon2. In one transaction, as the account: the link is taken (`GETDEL`, so it works once; Redis is not part
  of the transaction, so a reset that rolls back, after a stale account or a failed audit or commit, has still used
  up the link and the visitor asks for a new one), `Accounts.resetPassword` replaces the hash at the next seal version (a compare-and-set,
  `AccountStore.updatePassword`), and `account.password_reset` (`{sealVersion}`) is audited. An unconfirmed account
  also becomes `active` and confirmed in the same write (the link proved the address); its confirmation link is
  deleted and `account.confirmed` is audited too. Then every session of the account ends
  (`SessionStore.endAll`: one Lua script deletes each session in `gmshield:session:account:<id>`, its record and its
  current and previous token pointers, then the set; each logged `session.ended` with reason `password_reset`), and
  a new session starts: 200 `SessionGrant`. A seal-version rise alone would not end them, since a renewal issues a
  token under the new version.
- Lines `password_recovery.answered` (`outcome` `link_sent`, `google_only`, `no_account`, `not_recoverable` or, `held`),
  `password_recovery.refused` (`reason`), `password_recovery.reset` and `account.password_reset` carry ids, codes and
  counts only: no address, token or password reaches a line, an audit entry or a problem body.
- Not here: a reset by an administrator,
  and recovery by username. Changing the password while signed in is on [the Account page](#the-account-page).

## The Account page

_`accounts`, public contract 1.72.0_

`AccountSettings` behind
`AccountController`; the session token in `X-Session-Token`, every answer `no-store`, under the service credential
and outside the library session filter (each route checks its own session: `session.required` or
`session.renewal_required`, 401). Not behind the sign-up switch.

- `GET /api/v1/account` answers `AccountDetails{username, email, hasPassword, hasGoogle, tier, language, theme}`;
  `language` and `theme` are null until the account chooses them.
- `PATCH /api/v1/account/preferences` (`{language?, theme?, firstRun?}`) answers 204. Languages `pt-BR` and `en`, themes
  `illustrated`, `dark` and `light`; any other value, or a body that names neither, is `request.preference_invalid`
  (400) and nothing is stored. An absent field keeps what is stored (`coalesce`), so two changes at once both land.
  `V61__account_preferences.sql` adds the nullable columns `account.language` and `account.theme` with checks on
  those values (add-only). They are not sealed: a change raises no seal version, ends no session and is not audited.
- Every sign-in hands them to the frontend: `SessionGrant` gains optional `language` and `theme` (left out when null,
  and always on a renewal), set by `Sessions.start` from the account, so the Google callback, the username step,
  password sign-in, confirmation, recovery and a password change all carry them. The frontend writes each present
  value into its cookie; an absent one leaves the cookie alone.
- `POST /api/v1/account/password` (`{currentPassword, newPassword, language?}`): an account without a password
  (Google only) is `request.password_not_set` (400); then the 8.1 rules on the new password
  (`request.password_too_short`, `request.password_too_long`, `request.password_too_simple`,
  `request.password_breached`); then the current one,
  `request.current_password_wrong` (400), with exactly one Argon2 verify whatever the case (`Accounts
  .currentPasswordMatches`; a current password over 512 UTF-16 units gets the same answer without Argon2). A
  `language` other than `pt-BR` or `en` is `request.invalid`. Then, as the account and in one transaction,
  `Accounts.changePassword` replaces the hash at the next seal version (a compare-and-set, `active` accounts only;
  state and confirmed stay) and `account.password_changed` (`{sealVersion}`) is audited. Another change first (a
  stale seal version) is `session.renewal_required` (401) and changes nothing. After the commit every session of the
  account ends (`session.ended`, reason `password_changed`) and a new one starts: 200 `SessionGrant`. Then the
  notice `password-changed.<language>.txt` (kind `password_changed`, a link to `/forgot-password`, no token) goes to
  the account's address in its stored language, else the request's, after the answer; one that cannot be sent is
  logged (`mail.failed`, kind `password_changed`) and the change stands.
- Lines `account.preferences_stored`, `account.preferences_refused`, `account.password_changed`,
  `account_settings.password_changed` and `account_settings.password_refused` (`reason`) carry ids, codes and counts
  only: no address, password or token reaches a line, an audit entry or a problem body.
- [the guard](#slow-down-guessing-and-message-abuse) limits the current-password tries and counts the notice. Export and deletion are in
  [data-export-and-deletion.md](data-export-and-deletion.md).

## Change the email address

_`accounts`, public contract 1.73.0_

`EmailChange` behind
`AccountController`; every answer `no-store`, not behind the sign-up switch. The change takes effect only when a
link mailed to the new address is confirmed.

- `POST /api/v1/account/email` (`{email, currentPassword, language?}`, session): in order, an account with a Google
  id keeps the address Google gives it, `request.email_managed_by_google` (400); the 8.1 address check
  (`request.email_invalid`, stripped first); the address it has now, ignoring case (`request.email_unchanged`); the
  current password, as in the password change (`request.current_password_wrong`, one Argon2 verify). A `language`
  other than `pt-BR` or `en` is `request.invalid`. Then 202 whatever follows: a free address gets the
  `email-change.<language>.txt` mail (kind `email_change`, a link to `/confirm-email?token=`); an address another
  account holds (any account, compared without case) gets the `email-change-taken.<language>.txt` mail (kind
  `email_change_taken`: someone asked to move a GMshield account to this address, which already has one; nothing
  changed) and no link, so the answer reveals nothing; a mail that cannot be sent is logged (`mail.failed`, by kind) after the same answer.
- The link is 32 random bytes; Redis keeps `gmshield:email-change:<hex of vault.tokenHash("email-change", token)>` →
  `{accountId, sealVersion, email}` (the new address as a vault ciphertext bound to the account under the field
  `email_change`, Base64) for 24 hours, and `gmshield:email-change:account:<account id>` names the account's newest
  link: a newer request removes and replaces the older one, and a link the pointer does not name is dead. A link made
  before any change of the account (a seal-version rise) is dead too.
- `POST /api/v1/account/email/check` (`{token}`, no session): 204, or `request.email_change_invalid` (400) for a
  malformed, unknown, expired, used, replaced or stale link. It changes nothing (mail scanners open links).
- `POST /api/v1/account/email/confirm` (`{token, language?}`, no session): as the account and in one transaction,
  the link is taken (`GETDEL`: it works once, even if the transaction rolls back), no other account may hold the
  address now (else `request.email_change_invalid`), `Accounts.changeEmail` replaces the encrypted address and its
  fingerprint at the next seal version (a compare-and-set, `active` password accounts without a Google id; the V60
  partial unique index is caught as a refusal), and `account.email_changed` (`{sealVersion}`) is audited: 204. After
  the commit the notice `email-changed.<language>.txt` (kind `email_changed`, no link) goes to the old address in the
  stored language, else the request's; one that cannot be sent is logged (`mail.failed`, kind `email_changed`) and the
  change stands. Sessions are not ended: they renew under the new seal version. The new address signs in, the old
  one no longer does.
- The test-mode outbox (`/api/v1/test-mode/mail/latest`) recognises `/confirm-email?token=` links.
- Lines `email_change.requested` (`outcome` `link_sent`, `address_held` or, `held`), `email_change.request_refused`
  (`reason`), `email_change.refused` (`reason`), `email_change.confirmed` and `account.email_changed` carry ids,
  codes and counts only: no address, token or password reaches a line, an audit entry or a problem body.
- [the guard](#slow-down-guessing-and-message-abuse) refuses a request at the day total of mails (after the Google, address and unchanged checks,
  before the current password), counts the current password's tries on the account's own key, and limits the mails
  per address.

## Slow down guessing and message abuse

_`accounts`, public contract 1.74.0_

`Guard`, with counters in
Redis under `gmshield:guard:` (`GuardStore`, `RedisGuardStore`) and thresholds from `gmshield.guard.*`
(`GuardSettings`; the settings are in [configuration.md](configuration.md#settings)). No limit on Google sign-in or on signed-in API use, no CAPTCHA, no permanent
lock.

- Client address: the frontend sets `X-Client-Address` (trusted only beside its service credential, which every
  `/api/v1` call carries; it never forwards a browser's). `ClientAddress` reads only a literal IPv4 address (four
  dotted decimal parts) or IPv6 address, never a name; IPv6 counts by its /64 and an IPv4-mapped address as IPv4.
  Absent or anything else: only the address counters are skipped.
- Guessing: every password sign-in counts on the login as typed, stripped and lower-cased
  (`sign-in:login:<hex of vault.tokenHash("guard-login", login)>`, whether or not it names an account, so a username
  and an address are separate counters and a 429 never links an address to an account), and on the client address
  (`sign-in:address:<hex of vault.tokenHash("guard-address", IP or /64)>`). A current password on
  `/api/v1/account/password` or `/api/v1/account/email` counts on the account's own key (`sign-in:account:<id>`),
  which only those checks read. Check and count are one Lua script over all the attempt's keys: at 5 counted attempts
  or more, the next is refused until `last + 1 min x 2^(count - 5)` (at most the forget-after time) and neither
  checks the password (no Argon2) nor counts, so attempts sent at once cannot pass the threshold together. The right
  password clears the login key (or the account key) and gives back its unit on the address key (`HINCRBY -1`; when
  no attempt was counted since, the last time goes back to the epoch, so a give-back never starts a wait), so one
  owned account cannot reset an address; wrong, over-long and deleting-account answers stay
  counted. A successful recovery reset clears the account key and the login keys of its username and address. Each
  key is a hash (`count`, `last`) and expires 24 h after its last count. Anyone who knows a login can keep it waiting
  (at most the forget-after time, 24 h); a recovery reset or a Google sign-in is the owner's way out.
- Requests: each sign-up (`sign-up:address:<hash>`) and recovery request (`recovery:address:<hash>`) is checked and
  counted per client address in the same script, with the same waits; one refused for its input (a taken username,
  an invalid address) gives its unit back.
- Mails: `Guard.mayMail` reserves a mail in one script over the day window and the address's counter. Each address
  gets at most 3 mails per hour (`mail:<hex of vault.tokenHash("guard-mail", lower-cased address)>`, `INCR` then
  `PEXPIRE NX`); a further one is not sent, logged `mail.limited` (`kind`, `limit`), and the answer is unchanged. A
  flow whose mail carries a link (confirmation, recovery, email change) reserves first and writes the link only when
  the mail may go, so a held mail never replaces the last link sent (a held repeat sign-up does not retake the
  account either). The one exception is a brand-new account: its link is written with it, and its mail is reserved
  after; a held one is logged `sign_up.answered` `created_held`, and "Enviar de novo" sends a fresh link later; the mail is then sent marked reserved, so `GuardedMailer` (the primary `Mailer`, around the
  `QueuedMailer`) does not count it twice. Other mails are reserved by `GuardedMailer`. The notices
  `password_changed`, `email_changed` and `google_linked` are exempt from the per-address limit and from the day
  total's hold, but count toward it. The day window is the sorted set `gmshield:guard:mail-day` (scores are send
  times, members a time and a random id), and a mail is added only while it holds fewer than 400, except a notice, which is added past the total. At 400, sign-up,
  "Enviar de novo", recovery and email-change requests are refused before any lookup (logged at warn), until the
  oldest mail leaves the window. When the counters cannot be read, `GuardedMailer` does not send (`mail.failed`). A
  counted mail may still be dropped by the queue (`mail.dropped`).
- Refusal: 429, `request.too_many_attempts` (guessing and requests) or `request.mail_limit` (the day total), with
  `params.retryAfterSeconds` and a `Retry-After` header (the same whole seconds, rounded up), `no-store`. It comes
  before anything that reveals an account, so it is the same whether or not one exists. The OpenAPI document
  declares the 429 on the guarded routes and the `X-Client-Address` header on sign-in, sign-up and recovery.
- Lines `guard.failed` (`kind`, `failures`, `accountId` for the current password), `guard.refused` (`kind`,
  `retryAfterSeconds`) and `mail.limited` carry ids, kinds and counts only; no key or line holds an address, a login
  or an IP.

## Sessions that rotate and end

_`accounts`_

The accounts module's own Redis store;
Spring Session is not used. Redis holds only ids, times, flags and token hashes:

- `gmshield:session:<session id>`: the account id, the seal version the current token was issued
  under, `createdAt`, `lastSeenAt`, a rising `version`, the current token's hash with a `used`
  flag, and after a renewal the previous token's hash with its `overlapUntil`.
- `gmshield:session:token:<hex of vault.tokenHash("session", token)>`: the session id, for the
  current token and for every token a renewal retired (those live until the absolute end, so the
  reuse of a token two renewals old is still recognised). `gmshield:session:account:<account id>`
  is the set of an account's session ids, so that all can end at once (`SessionStore.endAll`).
- The record and the current token's pointer live as long as the shorter of what is left of the
  idle and the absolute timeouts; retired pointers live until the absolute end, and the account set
  at least as long as the absolute timeout from its newest session.
  Each replacement is one Lua script that first compares the stored `version`, so two renewals of
  one token can never both issue a token; ending a session removes it whatever its version.
  `lastSeenAt` is written at most once a minute.
- Sign-in and `POST /api/v1/session/renewal` alone issue a token, as `SessionGrant
  {sessionToken, expiresInSeconds, renewAfterSeconds}`; `expiresInSeconds` is what is left of the
  absolute timeout. A renewal makes the presented token the previous one until now + overlap.
- The previous token within the overlap serves ordinary calls; a renewal with it is
  `session.already_renewed` (409) and the session continues. After the overlap, once the newer
  token has served a call (or for any older token), it is reuse: the session ends, then
  `session.token_reused` is appended to the audit log (a failed append logs `audit.append_failed`
  and still refuses). The previous token after the overlap while the newer one was never used is
  `session.required` and the session is kept.
- `lastSeenAt` + idle or `createdAt` + absolute passed: the session ends, `session.required`.
- An account whose seal version rose above the session's answers `session.renewal_required` (401)
  on every call but a renewal, which issues the next token under the current seal version.
- A cookie or a Redis record of the format used before this session store is no session (`session.required`), never an error.

## The terms of use and the privacy notice

_`accounts`, public contract 1.87.0_

The frontend shows the two
texts. The backend records which version each account accepted. Both texts share one version, a date.

- `SignIn.TERMS_VERSION` is the current version. The contract publishes it as the example of `termsVersion`, and a
  frontend test compares it with the frontend's own constant. A change of either text is a new date in both.
- Sign-up and the username step take the `termsVersion` the person was shown. The current one is recorded. An absent one
  is recorded as `2026-11-16-draft`, the text the older frontend showed. Any other is `request.terms_outdated` (409)
  and nothing is created.
- An unconfirmed account that signs up again has its version and time replaced. One taken over by a Google sign-in or a
  password recovery is recorded as `none`, nobody's acceptance, so its owner is asked; an active account keeps its terms.
- `GET /api/v1/me` says `termsAccepted`: whether the account is on the current version. The frontend asks the question;
  no other route refuses an account on an older one.
- `POST /api/v1/account/terms` (`{termsAccepted, termsVersion}`) answers 204 and records the version and the time. It is
  `request.terms_required` (400) unticked and `request.terms_outdated` (409) for any version but the current one. An
  account already on it keeps its first time. Each change is audited as `account.terms_accepted` (`{termsVersion}`).
- The version and the time are not sealed, and there is no migration.
- Deploy order of the release that introduced the versioned terms: the backend, then the frontend.
- A later release that only changes the texts ships the frontend first, then the backend, and does not raise
  `MINIMUM_BACKEND_CONTRACT_VERSION`. The other order would ask every account to accept a date the old frontend cannot
  send. Until the backend follows, only new sign-ups (and accounts still on an even older version) are refused.
- Versions: `2026-12-03`, then `2026-12-11` (no new contract version: the privacy notice
  names Cloudflare, which carries the site's traffic and will hold the encrypted backups).
- Rolling back: the frontend first (it requires contract 1.87.0), then the
  backend, which writes the draft version again for new accounts; those are asked once the new backend returns. An
  unconfirmed account that signs up again under the rolled-back backend keeps its earlier recorded version.

## Security-incident notices

_`accounts`, V70, public contract 1.88.0_

An administrator tells every
account about a security incident, on screen and, on request, by mail.

- A notice has a pt-BR and an en text, each plain text of 1 to 500 characters with no line break (stripped first). It is
  never edited: it is withdrawn and another one published. At most one is shown (`incident_notice_shown`, a partial
  unique index of V70).
- `GET /api/v1/incident-notice` (any signed-in account, under `LibraryOwnerFilter`) answers `notice` (id, both texts,
  `publishedAt`) or null. The frontend shows it as text, never as HTML or a link.
- `GET /api/v1/administration/incident-notice` answers the notice published last, shown or withdrawn, with `mail`
  (`state` `sending`, `waiting`, `finished` or `stopped`; `total`, `sent`, `failed`, `continuesBy`, `startedAt`,
  `endedAt`) or null when never mailed. `continuesBy` is the earliest time sending goes on; `total` is at least
  `sent + failed` (an account confirmed after sending started, with an id up to the last one, is mailed too). `POST` (`{textPtBr, textEn, mail}`) publishes it (201). `POST …/{id}/mail`
  starts the mails (200). `DELETE …/{id}` withdraws it (204; again: 204, not audited).
- **Refusals:** `request.invalid` (400, `field` `textPtBr` or `textEn`, `min`, `max`), `request.notice_published` (409)
  while another one is shown, `request.notice_not_sendable` (409) once mailed or withdrawn, `request.not_found` (404)
  for an unknown notice and for anyone but an administrator.
- **Audit:** `incident.published` (`noticeId`, `mail`), `incident.mail_started` (`noticeId`, `total`),
  `incident.mail_finished` (no actor; `noticeId`, `total`, `sent`, `failed`), `incident.withdrawn` (`noticeId`,
  `sent`, `mailStopped`). Each change is one transaction under the lock of tier changes, with the actor checked again;
  sending and withdrawing lock the notice row first, so the tier lock is never held while a mail is handed over.
  Never the text; logs carry ids and counts only.
- **Mail:** to the confirmed accounts, active or blocked, with an id up to the highest one when sending starts, in the
  account's stored language; without one, pt-BR followed by en in the same mail (`accounts/mail/incident.*.txt`).
  `IncidentNotices.sendRound` runs every `GMSHIELD_INCIDENT_MAIL_EVERY` (1 min), on a virtual thread of its own
  (`IncidentMailSchedule`: never on the scheduler's shared thread; a tick while a round runs is skipped), and hands at most 20 mails straight to
  the `MailTransport` bean (Gmail's SMTP; test mode's outbox), not through the in-memory queue, so it sees each
  failure. Each mail is its own transaction under the notice row's lock (`select … for update`): the cursor is stored
  after each one, a restart goes on from it, and a withdrawal waits for at most one mail. A crash between a handover and
  its commit can send that one mail twice.
- **Limits:** each mail is counted in the guard's day window. It goes out only while the window holds fewer than
  `GMSHIELD_GUARD_INCIDENT_MAILS_PER_DAY` (300) mails, so 100 of the 400 stay free for the mails of accounts; then
  sending waits until the window has room (`continuesBy`, not before). A failed delivery gives its place back. No per-address limit applies. The account mails' limits are
  unchanged.
- A failed delivery is retried after a back-off (5 minutes after the first failed round, 30 after the second), so an
  SMTP outage costs few accounts; after three failed rounds it counts as `failed` and sending moves on. An account deleted, unconfirmed or unreadable meanwhile is skipped and not counted as sent; one whose address
  changed gets the mail at its current address. Withdrawing stops the mails not sent yet (`stopped`).
- Deploy order: the backend, then the frontend. Rolling back: the frontend first (it requires contract 1.88.0), then
  the backend; the earlier release ignores `incident_notice` (see V70), so nothing is shown or mailed until this one
  returns, when sending goes on from its cursor.

## The first-run guidance

_`accounts`, `library`, V72, public contract 1.90.0_

A new account no longer
gets a starter library: `SignIn.complete` (Google) and `SignUp` (password) create the account alone, with no system
and no campaign. `Library.STARTER_NAMES` and `Library.createStarter` are gone; the frontend's guidance suggests the
same names ("Sistema sem nome" / "Primeira campanha", "Untitled system" / "First campaign") and creates them through
`POST /api/v1/systems` and `POST /api/v1/campaigns`. The `language` of `CompleteSignIn` and `SignUpRequest` stays
(checked as before, the sign-up's still chooses its mails), but names nothing.

- `V72__first_run.sql` adds `account.first_run text not null default 'done'`, checked to `open`, `skipped` or `done`.
  Every account that exists when it runs, the reserved account included, is `done`; the backend writes `open` for an
  account it creates at a first Google sign-in or a password sign-up (`Accounts.create`, `createPassword`). A second
  sign-in changes nothing.
- `GET /api/v1/me` answers the required `firstRun`. `PATCH /api/v1/account/preferences` takes `firstRun` beside
  `language` and `theme` (each optional, an absent one kept by `coalesce`); a value other than the three, or a body
  that names none, is `request.preference_invalid` (400) and nothing is stored. Like the language and the theme it is
  a preference: not sealed, no seal version raised, no session ended, not audited.
- Tests that need a library create it as a user would: `StarterLibrary.create` (flow tests, over HTTP) and
  `TestLibraries.starter` (service tests).
- Deploy order: the backend, then the frontend (it requires contract 1.90.0; an earlier frontend ignores `firstRun`,
  and its new users start with no campaign, the screens' "no campaign" state). Rolling back: the frontend first, then
  the backend; the earlier backend ignores `first_run`, but creates the starter library again at a first sign-in.
  With the backend stopped, V72's header has the `alter table` that removes the column.
