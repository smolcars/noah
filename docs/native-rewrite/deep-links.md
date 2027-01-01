# OS deep links: build spec

Started 2026-10-24 (TODO backlog: "OS deep links (`bitcoin:`, `lightning:`, `lnurl`)"). React Native never handled these links. It registers only `com.noahwallet.<variant>` and Expo's dev scheme, and has no handler. So this is new on both platforms, not parity. The native apps already parse every one of these requests: Send's destination parser has accepted the SDK's forms since phase B (BIP-321 `bitcoin:` with `lightning=`, `ark=`, `req-ark` and `req-amount`; `lightning:` BOLT11, BOLT12 offers and bech32 LNURL; LUD-17 `lnurlp://`). A deep link is one more way into that same path.

## Schemes
- **Registered:** `bitcoin:`, `lightning:`, `lnurlp:` (LUD-17) and `noahwallet:`, in every variant (mainnet, signet, regtest).
- **Case:** iOS schemes are case-insensitive. Android intent filters aren't, so Android also registers `BITCOIN`, `LIGHTNING`, `LNURLP` and `NOAHWALLET`, which uppercase BIP-21 QR codes and processors use.
- **Noah-specific (`noahwallet:`):** Payment processors often link directly to a wallet using its own scheme. `noahwallet:` unwraps whatever payment request follows (with or without `//`): a wrapped `bitcoin:`, `lightning:` or `lnurlp://` URI, a bare destination (BOLT11 invoice, BOLT12 offer, bech32 `lnurl1…`, Lightning address, Ark address or Bitcoin address), or a BIP-21/321 query URI where `noahwallet:` replaced `bitcoin:` (restoring `bitcoin:` before handing to Send). An empty `noahwallet:` / `noahwallet://` link opens Noah without opening Send; unsupported inner schemes (`lnurlw:`, `lnurlc:`, `keyauth:`, `http:`, `https:`) are ignored. Shared vectors live in `apps/fixtures/payment-links.json`.
- **Not registered:** `lnurlw:`, `lnurlc:` and `keyauth:`. Noah doesn't do withdraw, channel or auth requests, and the parser already refuses LNURL-auth.
- **Unchanged:** `com.noahwallet.<variant>` stays as it is.

## Pay with Noah in the iOS share sheet

On iOS, share one payment string, payment link or image containing a single QR code. Pay with Noah accepts BOLT11 invoices, BOLT12 offers, Lightning addresses, LNURL-pay (bech32 or `lnurlp://`), Ark addresses and unified `bitcoin:` requests. Select just the request when sharing text. A checkout page URL alone does not identify a payment.

- A unified request keeps the Lightning invoice when present, so sharing it again checks the same invoice hash. Otherwise Noah uses its offer or Ark address. A required Ark address takes precedence. No automatic fallback follows a failed payment. Use Send for on-chain payments.
- Enter whole sats when the amount is open. Lightning addresses and LNURL-pay use the provider's Lightning invoice, amount limits and optional note. The extension shares no saved profile details. Use Send when a provider requires them.
- Review the recipient, method, amount and fee, then hold to send. The quote binds the invoice, including one returned by a callback. Confirmation checks the same wallet permission, notification settings and fee again. After setup, Noah can be closed.

On the first share after upgrading a wallet in private storage, open Noah once and let it finish setup. Resume the wallet if suspended. Noah keeps the latest validated request for up to ten minutes or until its invoice expires, whichever comes first. It waits for an unlocked wallet and an empty Send draft. Sharing never authorizes payment.

A background wake can service the old wallet. The first foreground setup checks registration and any required backup before moving the closed wallet and its journals together. If a backup fails, the wallet stays usable in its original location. Let the backup complete and reopen Noah to finish setup.

## Payment requests in iMessage and as web links

**iMessage (iOS):** the `NoahMessages` extension sends a request as a bubble, with or without an amount, and pays one from the chat. It shares the share sheet's code, wallet permit and rules. Messages owns the sheet: a fixed amount uses its short height, and an open amount its full height for the keypad. The bubble shows the requester's name and avatar, which Noah puts in the wallet permit when it closes. After paying, a "Paid" bubble replaces the request. Leaving Messages or swiping the sheet away during the success screen skips it, because iOS ends the extension at once; an invoice paid that way still can't be paid twice. "Paid" is the payer's word, so the requester is told to check in Noah.

**Shared links** from Receive and “Send as link” use `https://<server>/pay/<username>[/<sats>]#<bitcoin-address>`. The username and optional amount are public. Query parameters never select a recipient or change the amount. The browser keeps the on-chain address in the fragment. A short link pays the current holder of that username and can be paid repeatedly. Each new invoice expires independently. An incoming payment through the registered Ark address appears in history and may not match the local Receive card's address or invoice hash.

- **Preview** clients can fetch the page and its profile image without creating an invoice. The image falls back to the Noah boat.
- **In a browser**, the visible page asks for a barkd invoice for the specified amount or one the payer enters. The server never wakes the device for this request. The page combines the invoice, registered Ark address and optional on-chain address into the QR and “Open in another wallet”. Forwarded web payments carry the name “Payment link” when payer data is available. Direct Ark sends from this QR have no payment report.
- **Open in Noah** resolves the username through LNURL-pay on the app's own network, keeps a supplied amount fixed and uses Send's normal payer disclosure and comment flow. The iOS share extension retains its no-profile policy.
- **Compatibility** keeps `/pay#bitcoin:…` for old links, requests with an invoice note, requests without a supported local Lightning address or outside 1–1,000,000 sats, and interactive iMessage bubbles. The latter still replace their URL with `/pay#paid:bitcoin:…` when marked paid. These pages load no external data and never route payments by label.
- **Android with Noah:** an App Link. A verified link opens the payment sheet straight from the message. The server vouches for each variant's app in `/.well-known/assetlinks.json`, which must hold the certificate the installed app is signed with: our release key for direct APKs, and Google Play's app signing key for that package (Play Console → App signing), since Play re-signs Noah. When Android hasn't verified the link, the page's "Open in Noah" opens the same sheet.
- **iPhone with Noah:** the link opens the page, whose "Open in Noah" opens Send. The bubble is the way to pay without leaving the chat.

## Shared text and images (Android)
- **What:** Noah appears in Android's share sheet for plain text and images (`ACTION_SEND`, `text/plain` and `image/*`), so another app can share a payment request with it, such as a wallet sharing `lightning:<invoice>`, an invoice selected in a note or chat, or a screenshot or photo of a payment QR code. `PaymentActivity` registers it, so the request opens in the payment sheet over the app that shared it (below).
- **The request in the text** (`PaymentLinks.shared`): the first `bitcoin:`, `lightning:`, `lnurlp:` or `noahwallet:` link anywhere in it, unwrapped as a link is; else its first word that is a payment request on any network (BOLT11 invoice, BOLT12 offer, bech32 LNURL, Lightning address, Ark or Bitcoin address). Quotes and sentence punctuation around a word are dropped, and brackets too when they wrap it or have no partner in it, so a URI's own `(…)` stays. A BOLT12 offer split across lines (BOLT 12's `+` continuation) stays whole; nothing else joins across `+`. "Another network" includes testnet, which no Noah variant uses. Only the first 20,000 characters and 200 words are read, and a word the limit cuts is dropped, as its prefix could be another request.
- **Then:** the request takes a generic link's path exactly: the payment sheet, with the same gates, the payment-in-progress block and apply-once. Another network's request still opens the sheet, which shows the network error as Send does. Text with no request just opens Noah's main app; it never clears a link already held.
- **An image** (`SharedImageDecoder`): read only when the share has no text with a request in it. Its first QR code, light on dark too, is read off the main thread while the sheet shows its loading state, and its text goes through `PaymentLinks.shared` like shared text. An image Noah can't open, or with no QR code or no request in it, opens the main app as such text does. Images are scaled down until their longest side is at most 2,400 pixels, so a phone screenshot is read whole.

## NFC tags (Android only)
A tag holding one of these links, or a phone showing Noah's Receive, opens Noah when it's held to an unlocked phone outside Send (`NDEF_DISCOVERED`), and takes a link's path exactly. Send reads tags itself, and iOS needs its Tap to pay button: see "Tap to pay: paying" in [send-receive.md](design/send-receive.md).

## Behaviour
1. **Same as scanning.** A link takes exactly the path a scanned QR takes: Send opens on the To step, and the request is applied by the existing route (iOS `QRScanRoute.apply`, and Android's equivalent). Parsing, network checks, amount rules (fixed-amount offers, `req-amount`) and every error message are today's. There's no separate parser.
2. **Never pays by itself.** The user still reviews and holds to send.
3. **A payment in progress blocks it.** The link is rejected and the current payment is left exactly as it is when:
   - Send is locked by an in-flight payment;
   - Send is preparing or showing a review;
   - a recurring payment approval is open.

   Show "Payment in progress" with "Finish the current payment before opening another payment request." The message is the same on both platforms. A link from another app must never discard or replace something the user is reviewing (Sol review, 2026-10-24). Only a draft before review, such as the To or Amount step, follows what scanning does today.
4. **Gates:**
   - **App lock:** while the app is locked, hold the link in memory and apply it after unlock.
   - **No wallet:** with no wallet yet (onboarding), or behind a launch gate (suspended, recovery, notifications required), ignore it. Decide this when the link arrives, even if the app is also locked: a link that arrived behind a gate is dropped, and doesn't come back after the gate clears and the user unlocks.
   - **Nothing persisted:** a link is never saved to disk, so if the app is killed before unlock, it's gone.
5. **Applied once.** A cold start and a warm start both work. A link is applied once only: a rotation, fold, recreation or process restore must not apply it again.
6. **Privacy:** never log the link. It holds addresses, invoices and amounts. Logging the scheme alone is fine.
7. **Wide windows and folds:** as scanning (Send in its pane).

## Copy
The only new string is "Finish the current payment before opening another payment request." It uses the same English on both platforms. Hand-translate it into es, ja, ko and sv in `apps/i18n/<locale>/native.json`. Then run `bun apps/tools/translations.mjs extract`, then `bun apps/tools/translations.mjs`, then `--check`. Never run `translate`.

## Payment sheet (Android only)

Generic `bitcoin:`, `lightning:` and `lnurlp:` links (including their uppercase forms) and text or images shared with Noah open `PaymentActivity`, a small sheet over the app that opened them. It has a translucent window and a task of its own with no affinity, so Noah's main task stays behind the caller. `noahwallet:` links, NFC tags, shared text or images without a payment request, the launcher, widgets and Noah's own intents still open the main app. iOS has no equivalent: a link opens the app.

The sheet is short and sized to its content. It never shows Send's screens or an editable recipient. It reads the request at once (an LNURL is fetched) and drives Send's own `SendModel`, controller and journal:

- A request with its own amount goes straight to a summary: who (Lightning address, the LNURL's site, or the request kind, with its `text/plain` description), amount, Via, fee, total and Hold to send.
- An LNURL-pay endpoint that allows one whole-sats amount gets no amount entry, as in Send: the amount is shown as set by the request, and the sheet asks only for the note (if one is allowed) or goes straight to the summary.
- Any other request without an amount asks for one in sats. A Lightning address that takes a comment also gets an optional note. Send's limits line, the available balance and Send's limit errors are shown, and Review prepares the same summary.
- The recommended method is chosen automatically, and so is the Ark balance when both balances can pay on-chain.
- Paying shows Send's stage, phase lines and haptics, scaled to the sheet.
- A request Noah can't read offers only Close. A failed lookup or quote shows its reason (a service's own refusal included) and offers Try again.

The sheet keeps the launch and app-lock gates. A settled gate offers to open Noah without forwarding the payment; the user can return and tap the request again once the wallet is ready. A second link cannot replace an accepted request, and reviews in either Noah window block a new request. Rotation retains the in-memory request; process restoration drops it. No payment URI is stored in saved state. The wallet goes to the background only when both windows have stopped.

Only a successful payment submitted by this sheet closes it automatically, 1.5 s after Send's stage shows its result and once its journal is acknowledged. An uncertain, failed, already-paid or not-yet-broadcast result stays visible. Closing an unresolved result leaves the process-owned payment and journal intact. On-chain success here means broadcast, not confirmation.

Device checks JVM tests can't make: returning to the browser with Noah cold and already in Recents, rotation and process death, locked wallets (including the device-credential fallback), amountless requests, rejected second requests, live regtest success, pending and error outcomes, light and dark themes, small screens and keyboard entry.

### Lightning links

Settings → Lightning links shows which app opens `lightning:` links and leads to Android's chooser, whose Always is the only way to make Noah the default for a custom scheme. Android 16 (seen on a Pixel and the emulator) never replaces a "last chosen" entry: the first app ever picked from the chooser stays at its top for good, and Always is offered only for that app. So `lightning:` has its own filter with `sspPattern=".*"`. It is a closer match than a scheme-only filter (0x580000 vs 0x200000), and Android only honours recorded choices made at the closest match level. The chooser then lists every app with none on top, the user picks Noah and taps Always, and the default covers every `lightning:` link a browser sends. Two limits: the default covers the lowercase scheme only, so `LIGHTNING:` links still show the chooser; and Android drops an Always default when another app that handles the scheme is installed. Noah's choice is then kept as "last chosen", so the chooser offers Always next to Noah.

## Testing

- **Unit:**
  - each scheme reaches the same route as a scanned string;
  - the uppercase forms;
  - applied once across recreation;
  - held while locked and applied after unlock;
  - ignored with no wallet;
  - blocked while a payment is in flight.
- **Device:**
  - iOS: `xcrun simctl openurl <udid> '<link>'`, cold and warm.
  - Android: `adb -s emulator-N shell am start -a android.intent.action.VIEW -d '<link>'`, cold and warm, plus a rotation after opening.
- **Live, on `noah-bark08`:**
  - an LND BOLT11 invoice as `lightning:<invoice>`;
  - a `bitcoin:` address with `amount=`;
  - a BIP-321 URI with `ark=`;
  - each one opens Send with the request applied.

  `lnurlp://` needs HTTPS, which the regtest stack doesn't serve, so it's covered by fixtures.
