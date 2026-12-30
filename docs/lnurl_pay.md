# LNURL-pay payer data and comments

How Noah's server receives [LUD-18](https://github.com/lnurl/luds/blob/luds/18.md) payer identity
and [LUD-12](https://github.com/lnurl/luds/blob/luds/12.md) comments for a user's Lightning
address, and hands them to the user's app. Tracking issue:
[#162](https://github.com/smolcars/noah/issues/162).

Sending works without the server: both apps send the payer's name and Lightning address when an
LNURL-pay service asks for them (`SendRecipientService` on each platform).

## What is covered

Payments that barkd forwards. barkd receives the Lightning payment and forwards it to the
recipient's Ark address, so the app sees an Arkoor receive with no payment hash. The server
matches that delivery to the callback that requested the invoice.

Also Ark payments whose payer reports them: see
[Reported Ark payments](#reported-ark-payments). Noah's apps report theirs, so a payment to a Noah
recipient keeps its comment and payer data over Ark too.

Not covered yet:

- **The device-invoice fallback.** When barkd fails before issuing an invoice, the server wakes
  the recipient's phone to create one. That invoice carries no payer data or comment: the server
  can't match it to its payment yet. The payment itself goes through.
- **Direct Ark payments without a report.** Released app versions pay a Noah recipient over Ark
  only when no comment is attached, and don't report the payment (older ones take the address
  discovery returns for `ark=`). Nothing ties such a payment to its callback, so there is nothing
  to attach payer data to. See [Payer data on Ark payments](#payer-data-on-ark-payments).
- **Notifications** name the payer only on app versions that read the push's plain payer data (see
  [Notifications](#notifications)); older ones show "Payment received" as before.

## Settings

| Variable | Meaning |
| --- | --- |
| `LNURL_PAY_RECEIVE_METADATA_ENABLED` | Accept and store payer data and comments, and match mailbox deliveries to them. Off, the mailbox worker doesn't touch Redis. |
| `LNURL_PAY_RECEIVE_METADATA_ADVERTISED` | Advertise `payerData` and `commentAllowed`. Needs `ENABLED`. |

The two flags let a rolling deploy finish before wallets start sending data: turn on `ENABLED` once
no instance without this code is running, then `ADVERTISED` once every instance accepts the data.

Both Railway configs, `.railway/railway.ts` (signet) and `.railway/mainnet/railway.ts`, declare the
two with `preserve()`: they are set by hand in Railway, and an IaC apply keeps them rather than
deleting them. Signet has both set (2026-12-03). Mainnet has neither yet.

## Storage

Receive metadata lives in Redis under `lnurl_pay_receive:` (`server/src/cache/lnurl_pay_receive_store.rs`),
not in Postgres, unencrypted, and every key expires on its own; there is no cleanup job. A
record holds the recipient, its state, the amount, the Ark address, the payer data and comment,
and the invoice or report it waits for. It expires 2 minutes after the callback while it waits
for barkd's invoice, an hour after it while it waits for the payment or its report, and seven
days after it once matched. The per-recipient indexes (the 128-record quota, records by state,
deliveries kept for a late report), report tokens and reported VTXOs expire with the records
they serve. Each change to them runs as one Lua script with every key it touches passed in, so
the quota is exact. Keys expire in live Redis after their TTL; because Railway's Redis runs with
AOF and RDB persistence, expired values can remain in persistence files on disk until Redis
rewrites or snapshots them.

## Discovery

`GET /.well-known/lnurlp/{username}` includes

```json
"commentAllowed": 280,
"payerData": {"name": {"mandatory": false}, "identifier": {"mandatory": false}}
```

only while `ADVERTISED` is on and the server could pass them on for this recipient: barkd is
configured, the recipient has an Ark address, their mailbox authorization covers the next hour
(the mailbox worker must see the delivery), and they have fewer than 128 payments waiting to be
matched. Otherwise both fields are left out, so wallets don't offer a comment that would be lost.

It always lists its rails in `paymentOptions`
([lnurl/luds#303](https://github.com/lnurl/luds/pull/303)): `{"id": "lightning", "type": "lightning"}`,
and `{"id": "second", "type": "bark", "operator": "<Ark server key>"}` while the recipient has an
Ark address. `operator` is Noah's extension, proposed on #303: the Ark server's public key
(compressed, lowercase hex), so a wallet can tell before calling back whether it can pay the
option. It is left out until the server knows the key. Noah's apps skip a `bark` option whose
`operator` isn't their own Ark server. While `payerData` and `commentAllowed` are advertised, the
`second` option also lists `"reportMethod": "vtxo"` ([Report](#report)). Discovery with
`ark=<server key>` still returns the Ark address as `ark`, for released Noah apps.

## Callback

1. Before tracing or Sentry see the request, `redact_lnurl_pay_query_middleware` (the outermost
   layer) moves `payerdata` and `comment` out of the URI into a request extension. The query is
   limited to 7 KiB.
2. Payer data is at most 2 KiB of JSON. `name` is trimmed and at most 80 characters;
   `identifier` must be a valid Lightning address, at most 320 characters, and is stored
   lowercase with an IDNA domain. A comment is at most 280 characters. Control and bidirectional
   control characters are refused, except that a comment may break its line: `\r\n` and `\r`
   are stored as `\n`, and each counts as one character. An empty `comment=` counts as no comment
   (released Noah apps always send one).
3. On the Lightning rail, payer data or a comment sent where it can't reach the recipient (none of
   the conditions above, or the 128-record quota is full) is refused with an LNURL error, never
   dropped unseen. The one exception is the device-invoice fallback below: when barkd fails, the
   payment going through matters more than its label.
4. When the recipient qualifies, the server reserves a record before asking barkd for
   the invoice, then stores the invoice and its payment hash in it. A record is kept for every such
   payment, with or without payer data, so the app can show the payment as a Lightning address
   receive. If storing fails after barkd issued the invoice, the callback fails when payer data was
   sent (barkd's unpaid invoice expires), and otherwise returns the invoice unlabeled.
5. `paymentOption=second` returns the recipient's Ark address,
   `{"paymentOption": "second", "paymentDestination": "<address>"}`, for a whole number of sats.
   With `reportMethod=vtxo`, while the recipient qualifies as above, the server also reserves an
   `awaiting_report` record (with or without payer data) and returns a `report` URL and, when
   available, a separate `verify` URL. See [Reported Ark payments](#reported-ark-payments).
   Without a report nothing ties the Ark payment
   to its callback, so payer data and a comment are checked as above and then refused, never
   dropped unseen. Another `reportMethod` gets `Unsupported reportMethod`.
   `paymentOption=lightning`, or none, gets an invoice as above (with
   `"paymentOption": "lightning"` when it was asked for); any other value gets
   `Unsupported paymentOption`. With a `paymentOption`, the older `ark=` negotiation is ignored.

## Matching the delivery

barkd claims the payment's HTLC VTXOs and forwards the result to the recipient's mailbox, all in
one Arkoor message (one checkpoint). Each delivered VTXO's direct parent, before the claim's
checkpoint transaction, is one of those HTLC VTXOs. barkd's receive movement lists them in its
metadata (`htlc_vtxos`) and is found with `GET /api/v1/history?type=invoice&value=<bolt11>`.
Checked on regtest with barkd 0.8.0: a single 10,000-sat payment arrived as two VTXOs, each the
child (through a checkpoint) of a different one of the two HTLC VTXOs barkd listed, and further up
both chains shared the Ark server's own VTXOs. Split payments are therefore normal, and only the
nearest HTLC ancestors identify the payment.

For an Arkoor message to a recipient with waiting records, the mailbox worker:

1. stores the decoded delivery, keyed by mailbox checkpoint, for an hour;
2. looks up barkd's movement for up to 16 waiting records at a time (8 concurrently), newest
   first;
3. matches a record when the movement's payment hash is the record's, every HTLC VTXO is in the
   delivery's history, every delivered VTXO descends from one of them, the outputs pay the stored
   address on our Ark server, and their total is the amount barkd says it forwarded;
4. marks the record ready, sends the usual push with the payer data, and advances the mailbox
   checkpoint. The record (Redis) and the checkpoint (Postgres) aren't written together: if the
   worker stops in between, the message replays, finds its delivery already matched and pushes
   again. The worst case is a second notification, never a lost payment or label.

A movement barkd still reports as pending, or a failed lookup, keeps the checkpoint where it is,
and the message replays. The rest of the recipient's
mailbox, Lightning claims included, waits behind it, so the first retry two minutes or more after
the delivery's first read lets it go through as an ordinary payment without payer data (or with the
record it did match): with the default backoff, about two and a half minutes in. More waiting records than one page
end the session without advancing, and the replay checks the next page. This runs while catch-up
notifications are suppressed too. The mailbox worker never receives the payment preimage.

A record not matched within an hour of its callback expires, so a late payment arrives without
metadata. A matched one is listed for seven days after its callback.

## Payment verification

When the LNURL-pay callback includes a private `verify` URL, the checkout polls
`GET /v0/lnurlp/verify/{token}`. For Lightning invoices, the [LUD-21](https://github.com/lnurl/luds/blob/luds/21.md)
`OK` response includes the original `pr`, a boolean `settled` and a nullable `preimage`.

- For a **barkd invoice**, Noah checks barkd history for a successful receive of the exact
  invoice. Noah checks any preimage against the invoice's payment hash before returning it.
- For a **device invoice**, including after a barkd failure, Noah calls `CheckLightningReceive`
  on the configured Ark server with the payment hash and `wait=false`. Only `SETTLED` for
  the exact invoice counts as paid. The mailbox notification comes before the phone claims
  the payment. The RPC supplies no preimage, so `preimage` stays `null` even after settlement.

For **direct Bark payments**, Noah follows the [draft payment options extension](https://github.com/lnurl/luds/pull/303)
when it reserves a [reported Ark payment](#reported-ark-payments). The response echoes the
callback's `paymentOption` (`second`) and `paymentDestination`. It omits `pr` and `preimage`.
Unreported payments and legacy `ark=` callbacks have no verification URL for direct Ark payments.

- While waiting for a match, `settled` is `false` and `paymentReference` is `null`. An accepted
  report alone leaves the payment pending.
- Once the reported VTXOs match a mailbox delivery for this address, Ark server and exact amount,
  `settled` becomes `true`. Either the report or the delivery can arrive first. Noah returns a
  stable `paymentReference` for the whole payment by hashing the compact JSON array of sorted
  recipient VTXO IDs with SHA-256 and encoding it as lowercase hex. This is a Noah reference
  for reconciliation, with no raw output IDs or payer data.

An unknown or expired URL returns `ERROR` with reason `Not found`. A failed lookup, a different
invoice or an invalid proof returns `ERROR` with reason `Verification unavailable`.

Anyone with the URL can check payment and retrieve any available preimage. Keep it out of access logs.
Noah redacts the token before tracing and Sentry. Redis maps the hash of a random 32-byte token
to the invoice and its source or the Ark record ID under `lnurl_verify:` for 24 hours from issuance.
Unmatched Ark records expire after one hour. Polling never extends either window. If storing the
mapping fails, the callback still returns the invoice or destination without `verify`.

## Reported Ark payments

The server side of the [report](#report). A callback with `paymentOption=second&reportMethod=vtxo`
returns `report`: `https://<domain>/v0/lnurlp/report/<token>`, where the token is 32 random bytes
(base64url). Only its SHA-256 is stored, and the outermost middleware swaps the path for
`/v0/lnurlp/report/redacted` before tracing or Sentry see the request. The record counts towards
the 128-record quota like any other.

`POST <report URL>` with `{"vtxoIds": ["<txid>:<vout>", …]}` (1 to 64 distinct IDs, body at most
16 KiB, the callback's rate limit) answers `{"status": "OK"}` once the report is recorded, also
for the same report again. It answers `{"status": "ERROR", "reason": …}` when the URL is unknown
or its record can no longer be matched, when the record already has a different report, or when
another record's report named one of these VTXOs (the first report that names a VTXO binds it,
for an hour while unmatched and seven days once matched). Both settle the report. As LUD-01 says, only the body counts: the
server also sets 200, 404 or 409, but clients ignore status codes. Anything else (no answer, a
timeout, a body that isn't one of these, such as a proxy's error page or a rate limiter's plain
text) is worth retrying. So when the server can't record a report (Redis failing, say),
it answers in plain text rather than with `ERROR`, and the same report sent again records it.

For an Arkoor message to a recipient with records waiting for a report, the mailbox worker:

1. matches a record whose report names exactly the delivered VTXOs, when they pay the record's
   address on our Ark server and add up to its amount. That record follows the same push, ready
   and checkpoint path as a barkd-forwarded payment. Reported payments are checked before barkd's.
2. otherwise, if an unreported record fits by address and amount, waits for its report: the payer
   reports right after paying, so the delivery usually comes first. It polls every 250 ms for up to
   `MAILBOX_WORKER_LNURL_REPORT_WAIT_SECS` (default 15) after it first stored the delivery, while
   that one recipient's later messages wait.
3. without a report by then, keeps the delivery for an hour at most, sends a plain push and moves
   on. A report that comes later binds the kept delivery, if the worker saw it after the record's
   callback, and makes the record ready; the app shows the payer data on its next sync of the
   list, without a second push. A report can bind before the worker commits its checkpoint; if
   the worker then stops, the replayed message finds its delivery already bound and pushes it
   with the payer data.

Both sides write first and look second (the report before looking for a kept delivery, the worker
keeping the delivery before looking for reports once more), so a report and a delivery that cross
always find each other.

## App API

`POST /v0/lnurlp/receive_metadata/list`: the caller's ready records, newest first, up to 100 per
page. When older records remain, the response includes `next_cursor`, which the app passes as
`{"cursor": "..."}` to fetch the next page until `next_cursor` is omitted.
Each has the `amount_sat` the recipient received (after barkd's fee), a `target` naming the wallet
movement, and the optional `payer_data` and `comment`. `target` is
`{"type": "ark_output_vtxos", "vtxo_ids": [...]}`: the exact output VTXOs of one Arkoor receive.
`lightning_payment_hash` is reserved for device invoices and not produced yet.

There is no acknowledgement: the server lists a record until it expires, seven days after its
callback, and then it's gone. The app matches a record only to a movement with exactly those
output VTXOs, never by amount or time, and stores it in Bark's movement metadata so it is backed
up with the wallet. A record already stored is left alone; one whose movement hasn't synced yet,
or whose write didn't stick, is tried again by a later pass.

Values are payer-provided and unverified; show them as such.

## Notifications

The visible "Payment received" push for a matched payment names the payer (and shows the comment)
even when the app isn't running, including after the user swiped it away. The title is the payer
(`Name (⚡ identifier)`), the body "Sent you {amount}" with the comment below. The push carries the
payer data in plain form, so Apple, Google or a UnifiedPush distributor can read it, as they can
the amount. Until 2026-12-04 it was encrypted under a per-install notification key; that was
dropped for simplicity, to be revisited for all pushes at once.

- **Structured, not text.** The push carries JSON (amount, name, identifier, comment), so the
  device writes the notification in the user's language and can shorten it, for example for a
  watch.
- **Written on the device before display.** iOS: the `NoahNotificationService` extension, which
  iOS runs for every push marked `mutable-content`, also after a force-quit; it reads the app's
  language and amount unit from the widget snapshot in the app group. Android: the Firebase and
  UnifiedPush handlers, which build Noah's notifications already. Anything they don't recognise
  shows the server's own text.

The apps store the payer data with the payment in a pass after each foreground sync, as described
under [App API](#app-api). History names the payer on the row, and the payment's details show
"Name" and "Lightning address" on their own rows, with the comment as its note. While Noah is
in front, a session-owned wallet notification observer also triggers the pass for successful
`bark.arkoor` receives. It tries immediately, then after delays of 2 and 5 seconds, stopping once
the exact movement contains the metadata. Empty or busy passes still retry: the server may not
have marked the record ready yet. Each attempt uses the usual foreground admission and sync
slot; retries release that slot while waiting. Wallet database changes refresh History after the
write, without a manual refresh. This works with notifications denied or push delivery unavailable;
push receipt no longer triggers metadata retrieval. The minute pass remains the fallback for
missed events and records that become ready after the short retries.

### Push format

The visible push for a matched payment keeps its title and body ("Payment received", "You
received … via Ark.") and its data (`notification_type: "ark_payment_received"`, `vtxo_ids`), and
adds:

```json
"lnurl_pay_receive": {"v": 2, "amount_sat": 9880, "payer_data": {"name": "…", "identifier": "…"}, "comment": "…"}
```

`payer_data` and `comment` are left out when the payer sent none. `amount_sat` is what the
recipient received. Version 1 carried the same content sealed (`id`, `sealed`); apps read only
version 2. `apps/fixtures/lnurl-pay-receive-notification.json` holds examples for the server's and
both apps' tests. Every visible APNs push is marked `mutable-content`, so the extension sees them
all and must pass through those it doesn't recognise. The largest possible content still fits
APNs's and FCM's 4 KB limits (tested).

The server marks the record ready before it sends this push, so a list right after the push
already includes it.

### iOS notification service extension: one-time Apple setup

Needed before a device or signed build contains the extension, including the signed builds
`native-telegram-ios.yml` makes on every push to master; simulator builds and CI tests sign ad hoc
and don't need it. Status: **done** (2026-12-03): the three App IDs are registered, and the runner
signed Signet and Mainnet archives with the extension.

1. For each variant, an App ID for the extension, `<app bundle ID>.NotificationService`:
   `com.noahwallet.mainnet.NotificationService`, `com.noahwallet.signet.NotificationService`,
   `com.noahwallet.regtest.NotificationService`.
2. Enable App Groups on each and add the variant's group (`group.com.noahwallet.mainnet`,
   `.signet`, `.regtest`), which the app and widget already use.
3. Release archives sign automatically on the self-hosted runner (`-allowProvisioningUpdates` in
   `native-release.yml`), so Xcode can create the profiles for these App IDs if its account may;
   otherwise create App Store profiles for them by hand. Check with one archive before tagging a
   release that contains the extension.

Reading:

- [UNNotificationServiceExtension](https://developer.apple.com/documentation/usernotifications/unnotificationserviceextension)
- [Modifying content in newly delivered notifications](https://developer.apple.com/documentation/usernotifications/modifying-content-in-newly-delivered-notifications)
- [Generating a remote notification](https://developer.apple.com/documentation/usernotifications/generating-a-remote-notification)
  (`mutable-content`)
- [Pushing background updates to your app](https://developer.apple.com/documentation/usernotifications/pushing-background-updates-to-your-app)
  (why a silent push can't do this: it is throttled and not delivered to a force-quit app)
- [Receive messages in an Android app](https://firebase.google.com/docs/cloud-messaging/android/receive)
  (data messages reach a swiped-away app, not a force-stopped one)

## Payer data on Ark payments

Decided on 2026-11-28. It covers payments from Noah apps that go over Ark instead of Lightning, so
the comment and payer data reach the recipient without barkd. Both sides are built: the server's
in [Reported Ark payments](#reported-ark-payments), the apps' on bark-bolt-ffi 0.13.1-alpha.1,
which carries the [bark change](#bark-change).

### The gap in `paymentOptions`

LUD-12 comments and LUD-18 payer data date from when every callback returned its own invoice, so
a service could always tie a payment to its callback. `paymentOptions`
([lnurl/luds#303](https://github.com/lnurl/luds/pull/303)) adds rails whose destination may be
reused, such as a static Ark address or an on-chain address. A comment sent for such an option
reaches the service, but the service can't tell which payment it belongs to, so it is lost
unseen. #303 keeps `commentAllowed` and `payerData` at the top level and can't limit them to some
options.

What we would propose on #303: comments and payer data reach the recipient on an option only when
the service can tie the payment to its callback. That holds for Lightning (one invoice per
callback), for a destination issued per payment, and for a report both sides support (below). Our
server refuses them on `second` without a report ([Callback](#callback), step 5), and Noah's apps
send them on a `bark` option only when it takes a report; otherwise a payment with a comment goes
over Lightning.

### Report

A proposed extension to `paymentOptions`, built so others can adopt it; whether #303 takes it is
open. The payer tells the service which payment was its own, after or just before paying. Three
fields, named apart in the way #303's proposed `verifiable` sits beside `verify`:

- **The option** lists the method it accepts: `"reportMethod": "vtxo"`. A name rather than a
  boolean, so a stronger method later gets its own name instead of changing what an existing one
  means. It may become a list if a service needs to accept an old and a new method at once.
- **The callback request** repeats it, `reportMethod=vtxo`: the wallet promises to report, so the
  service keeps the comment and payer data for the match instead of dropping them.
- **The callback response** carries `"report": "<url>"` beside `paymentDestination` (and `verify`,
  if any). The URL holds at least 128 random bits and names that one callback. It is a capability:
  keep it, and what is reported to it, out of logs.

Methods:

- **`vtxo`** (bark): after paying, `POST <report URL>` with
  `{"vtxoIds": ["<txid>:<vout>", …]}`, the VTXOs the send created for the recipient.
- **`tx`** (on-chain, later): before broadcasting, the wallet posts the signed transaction. Only the
  payer has it until then, and the service can check the outputs and amount at once, as with
  BIP70's Payment message. A txid reported after broadcast would prove nothing, since anyone
  watching the address sees it. A fee bump posts the replacement to the same URL; it must spend
  the same inputs. The alternative, a fresh address per payment derived from the user's on-chain
  xpub, needs no report but lets our server see all of the user's on-chain activity.

### Flow

1. **Discovery.** The server lists `lightning`, and `second` (type `bark`) with the Ark server's
   public key as `operator` (as proposed on #303) and `"reportMethod": "vtxo"`. The app offers
   Ark only when the operator is its own Ark server. `ark=<server key>` at discovery keeps working
   for released apps.
2. **Callback.** `paymentOption=second&reportMethod=vtxo`, with `amount`, `payerdata` and `comment`
   as today. The server reserves a record for the recipient and returns the Ark address as
   `paymentDestination` plus `report` and, when available, `verify`.
3. **Payment.** The app keeps the report URL with the payment in the send journal before paying,
   as it keeps the invoice on the Lightning rail, then pays with `send_arkoor_payment`.
4. **Report.** Right after `send_arkoor_payment` (or the check that later proves the payment), while
   the wallet that paid is open, the app reads the VTXOs the send created for the recipient from
   its movement (`metadata.destination_vtxos`, see [bark change](#bark-change)) and journals them
   with the receipt. It then saves the report and posts it (`LnurlPayReports` on each platform);
   a paid attempt restored from the journal saves it again, in case Noah stopped in between. Only
   an `OK` or `ERROR` body settles a report (LUD-01); after anything else it is posted again on
   later foreground passes, outside the wallet locks, for an hour. A failed report never makes the
   payment fail.
5. **Match.** The server matches the reported set against one delivery to the recipient that the
   mailbox worker saw, in either order. It also checks that every VTXO pays the recipient's
   address on our Ark server, that they add up to the callback's amount, and that no other
   report bound any of them. The first valid report binds the set; the same set again is
   accepted, a different one refused. The record then becomes ready and follows the existing
   push and list path, so the recipient's app needs no change.

Recurring payments do the same. A payment with a comment goes over Ark only through an option
that takes a report; otherwise over Lightning, as before.

### Why report the recipient's VTXOs

- Before delivery only the payer and the Ark server know these VTXO IDs, so nobody else can attach
  payer data to someone else's payment. The recipient and our server learn them on delivery.
- The payer's spent VTXOs would need no bark change, but whoever paid those VTXOs to the payer also
  knows their IDs and could report the payment as theirs, or block its payer data.
- The mailbox confirms delivery. The payer chooses which callback to credit when two callbacks
  have the same destination and amount. Each delivery can settle only one callback, and
  `paymentReference` does not prove the payer's identity.

### Why report and verify use separate URLs

The payer posts the recipient's VTXO IDs to `report` so Noah can identify the delivery.
A checkout can independently [check settlement](#payment-verification) with `verify`.
The URLs have independent tokens, so a checkout with the read-only URL cannot submit a report.

### bark change

bark records the spent and change VTXOs on an arkoor send's movement, but the VTXOs it creates for
the recipient only live in the send's checkpoint, which bark deletes when the send is done.
[bark MR 2610](https://gitlab.com/ark-bitcoin/bark/-/merge_requests/2610) made
`send_arkoor_payment` return the movement ID, which isn't enough on its own.
[bark MR 2907](https://gitlab.com/ark-bitcoin/bark/-/merge_requests/2907) stores them as
`metadata.destination_vtxos` when the movement is created, as lightning movements keep
`htlc_vtxos`. bark merged it on 2026-12-01, after lib-0.9.0. Until a bark release includes it,
branch `lib-0.9.0-destination-vtxos` of [hsjoberg/bark](https://gitlab.com/hsjoberg/bark)
carries it on lib-0.9.0, the bark version bark-bolt-ffi 0.13.0 builds on. The pre-release
[bark-bolt-ffi 0.13.1-alpha.1](https://github.com/smolcars/bark-bolt-ffi/releases/tag/v0.13.1-alpha.1)
is 0.13.0 built on that branch, and both apps use it until a release builds on bark's own.
Without the change, the apps find no VTXOs to report and skip the report, so the recipient's
notification and History never name the payer; bark-bolt-ffi 0.13.0 lacked it.

### Later: an address pool

A fresh address per payment, as ArkLabs does, needs no report at all and also names payers using
other bark wallets. Noah can't wake the phone for every callback, so the app would upload a pool
of addresses ahead of time:

- bark already knows their keys, they are in the backed-up wallet database, and a pool well under
  bark's VTXO key gap limit (250) is found again on recovery from the seed phrase.
- The server hands out one only for a callback with payer data or a comment, and puts an
  address back once its callback expires unpaid (the amount check guards a late payment).
- Draining the pool is the DoS risk, limited per recipient. An empty pool falls back to the
  static address, with a report from Noah payers, so payments always go through.

Ruled out: the server deriving addresses from the wallet's VTXO xpub. bark refuses an arkoor
VTXO for a key it hasn't revealed yet (only seed recovery scans ahead), the server's indices would
mix with the wallet's own, and the xpub would let our server recognise every VTXO a user spends,
including in payments to other Noah users.

## Open items

- Confirm barkd forwarding is enabled on mainnet; without it, payments use the device-invoice
  fallback, which carries no payer data.
- Ask barkd to keep `htlc_vtxo_ids` on a settled receive, or to list the VTXOs it delivered, so
  [matching](#matching-the-delivery) doesn't depend on keys in barkd's movement metadata.
- Pay Lightning addresses with bark's payment origin (`pay_lightning_invoice_with_origin`, not in
  bark-bolt-ffi yet), so the movement's `sent_to` is a `lightning-address` that any bark tool
  reads. Today the apps write the address in `noah.repeat_payment`, after the payment succeeds.

## Rejected alternatives

- **Matching by amount and time.** Two payments of the same amount would get each other's payer
  data.
- **Sending callbacks with payer data to the phone instead of barkd.** Those payments would need
  the phone to answer, and lose barkd's forwarding while it is offline.
- **Using the spent VTXOs for Ark payments.** See
  [Why report the recipient's VTXOs](#why-report-the-recipients-vtxos).
- **Deriving Ark addresses on the server.** See [Later: an address pool](#later-an-address-pool).
