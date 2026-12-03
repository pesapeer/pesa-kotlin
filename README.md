# Pesa Checkout for Android and Kotlin Multiplatform (co.pesa:checkout)

[![CI](https://github.com/pesapeer/pesa-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/pesapeer/pesa-kotlin/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/co.pesa/checkout.svg)](https://central.sonatype.com/artifact/co.pesa/checkout)

Native card payments on a Pesa intent for:

- Android apps (plain Kotlin or Compose).
- Kotlin Multiplatform apps. One coordinate resolves Android, iOS and JVM
  from `commonMain`.

Native iOS apps use [pesa-ios](https://github.com/pesapeer/pesa-ios)
instead. Flutter apps use [pesa-flutter](https://github.com/pesapeer/pesa-flutter).

The app shows its own card fields. The SDK sends the card once to
`checkout.pesa.co` over pinned TLS. It runs 3-D Secure in a full-screen
page inside the app. It returns the result the device saw.

## Modules

| Artifact | Content | Targets |
|---|---|---|
| `co.pesa:checkout` | Client, card validation, 3-D Secure page. | Android, iOS (static framework `PesaCheckout`), JVM. |
| `co.pesa:checkout-ui` | Compose Multiplatform card form (`PesaCardForm`) and `PesaSecureScreen`. | Android, iOS, JVM. |

## Install

Maven Central:

```kotlin
dependencies {
    implementation("co.pesa:checkout:0.3.0")      // client
    implementation("co.pesa:checkout-ui:0.3.0")   // Compose card form (optional)
}
```

Requirements: minSdk 24. For a Kotlin Multiplatform app, add the same
coordinates to `commonMain`.

## How a payment works

1. Your server creates an intent: `POST /v1/intents` on the Pesa API.
   Set `returnUrl` to an https app link of your app.
2. Your server gives the app `id` and `clientSecret`. Never the API key.
3. The app collects the card with `PesaCardForm` inside `PesaSecureScreen`.
   You can use your own fields instead.
4. The app calls `payWithCard`. The SDK posts the card, polls the result,
   shows the 3-D Secure challenge when the issuer asks, and closes it when
   the attempt settles.
5. **Your server trusts only the gateway.** It fulfils the order on the
   `intent.state_changed` event or on `GET /v1/intents/{reference}`.
   It must not trust the result the app saw.

## Example

```kotlin
val checkout = PesaCheckout(PesaCheckoutConfig(pins = listOf("<pin 1>", "<pin 2>")))

// Read amount, currency, needsEmail and the offered methods for the screen.
val session = checkout.session(intentId, clientSecret)

val result = checkout.payWithCard(
    intentId, clientSecret, formState.toCard(),
    email = formState.email.takeIf { session.needsEmail },
    openChallenge = challengePresenter(ChallengeSurface.IN_APP, activity),
)
formState.clear()

when (result.state) {
    IntentState.SETTLED, IntentState.AUTHORIZED -> showSuccess()
    IntentState.OPEN -> showDecline(result.attempt?.failureReason)   // the customer can try another card
    else -> showClosed()                                             // EXPIRED or CANCELLED
}
```

`challengePresenter(surface, activity)` picks where the challenge shows.
`ChallengeSurface.IN_APP`, the default, is a full-screen web view inside
the app (`PesaChallengeActivity` on Android, a `WKWebView` controller on
iOS). The customer never leaves the app. The page has a close button and
no title; pass `title = "…"` for one. Closing asks "Cancel this payment?"
first; a customer who confirms gets `PesaCheckoutException` with
`Code.CHALLENGE_CANCELLED`.
`ChallengeSurface.BROWSER` is the system browser (Custom Tabs,
`SFSafariViewController`); with it the intent's `returnUrl`, your app
link, brings the user back. Any `ChallengePresenter` of your own works too.

If the system kills the app during the challenge, call
`checkout.await(intentId, clientSecret)` on return to continue the wait.

## Saved cards

A customer can keep a card for the next payment. Your server must set
`customerReference` on the intent. Without it, the session offers no saved
cards and ignores `saveCard`.

The session tells the form what to show:

- `canSaveCard`: the form may show the "Save this card" switch.
- `savedCards`: the customer's cards, most recently used first. Each has
  `brand`, `last4`, `expiry` (MM/YYYY) and `holderName`. The list is empty
  when there are none.
- `savedCardSecurityCode`: `REQUIRED`, `OPTIONAL` or `NEVER`. It tells
  the form when to ask for the CVV again. A missing or unknown value reads
  as `NEVER`.

### The picker

With saved cards, `PesaCardForm` is a payment sheet: one rounded list with
hairlines between the rows.

- One row per saved card: the brand on a small white chip, `•••• 0165` on
  the first line and `Expires 09/28` under it, and a radio at the end. The
  selected row has a filled radio and a semibold title.
- An expired card stays in the list, greyed, and reads `Expired`. It
  cannot be selected. The form selects the first card that has not
  expired.
- With `REQUIRED` or `OPTIONAL`, the selected row takes the CVV in a
  narrow field at its end. With `NEVER` there is no CVV field.
- "Use another card" is the last row. Selecting it opens the card fields
  in the same list. "Save this card for next time" is their last line
  while `canSaveCard` is true. Pass `showSaveCardSwitch = false` and place
  `PesaSaveCardSwitch(formState)` yourself if your screen has its own spot
  for it.
- Colours come from your `MaterialTheme.colorScheme` (`surface`,
  `outlineVariant`, `onSurfaceVariant`, `primary`, `error`), so a dark
  colour scheme gives a dark sheet. The brand chip stays white so the
  marks read on any surface.
- `PesaCardForm(theme = PesaCardTheme(…))` lays the list out.
  `separateRows` draws a box per row, `rowSpacing` apart, with the card
  fields in their own box under "Use another card"; `selectedRowBorder`
  outlines the selected row. `brandChip = false` shows the bare brand
  mark. `anotherCardFirst` moves "Use another card" above the saved
  cards, `anotherCardSubtitle` gives it a second line and
  `anotherCardLeading` its mark.
- Brand names from the gateway are read in any case, with or without
  spaces, `_` or `-`. `mc`, `americanexpress`, `cup` and `chinaunionpay`
  are understood (`CardBrand.parse`).

Your pay button names the selected card.
`formState.payLabel("1.00", "GBP")` gives "Pay £1.00 with •••• 0165" while
a saved card is selected and "Pay £1.00" otherwise, in the form's
language. `formState.payLabel(title)` adds the card to your own title. `formState.selectedSavedCard` has the card if you
compose the label yourself.

```kotlin
Button(onClick = { pay() }, enabled = formState.complete(nowYear, nowMonth)) {
    Text(formState.payLabel("1.00", "GBP"))
}
```

### Paying

```kotlin
val formState = PesaCardFormState(session)

val saved = formState.selectedSavedCard
val result = try {
    if (saved != null) {
        checkout.payWithSavedCard(
            intentId, clientSecret, saved.token, formState.toSavedSecurityCode(),
            email = formState.email.takeIf { session.needsEmail },
            openChallenge = challengePresenter(ChallengeSurface.IN_APP, activity),
        )
    } else {
        checkout.payWithCard(
            intentId, clientSecret, formState.toCard(),
            email = formState.email.takeIf { session.needsEmail },
            saveCard = formState.savesCard,
            openChallenge = challengePresenter(ChallengeSurface.IN_APP, activity),
        )
    }
} finally {
    formState.clear()
}
```

Rules:

- The token is opaque. Do not log it, show it or put it in a URL.
- The SDK sends the token and the CVV in the request body only.
- `payWithSavedCard` wipes the CVV array before it returns.
- The gateway keeps a card only after a successful charge. A decline
  keeps nothing.
- A refused token gives `INVALID_CARD`. Ask the customer to choose
  another card.
- The 3-D Secure challenge and the result are the same as for a typed
  card.

## Apple Pay and Google Pay

The session lists the wallets the checkout offers. A wallet is offered
when `session.methods` has `apple_pay` or `google_pay` and
`session.wallets` has its configuration: `session.offers(WalletKind.ApplePay)`.
Your server can turn a wallet off for one payment with `excludeMethods`
on the intent.

The SDK opens the platform's wallet sheet, sends the wallet's token to
the checkout once, and follows the attempt as it does for a card.

```kotlin
val sheet = GooglePaySheet(activity)                 // Android: a ComponentActivity
// val sheet = ApplePaySheet("merchant.com.example") // iOS: your Apple Pay merchant ID
// val sheet = walletSheet(activity, "merchant.com.example") // KMP common code

if (checkout.canPayWithWallet(session, WalletKind.GooglePay, sheet)) {
    // show the Google Pay button
}

val result = try {
    checkout.payWithWallet(
        intentId, clientSecret, WalletKind.GooglePay, sheet,
        email = email.takeIf { session.needsEmail },
        openChallenge = challengePresenter(ChallengeSurface.IN_APP, activity),
    )
} catch (e: PesaCheckoutException) {
    when (e.code) {
        PesaCheckoutException.Code.WALLET_CANCELLED -> return   // the payer closed the sheet: show nothing
        PesaCheckoutException.Code.WALLET_UNAVAILABLE -> hideWalletButton()
        else -> showError(e.message)
    }
}
```

What the SDK does:

- `payWithWallet` reads the session. It throws `WALLET_UNAVAILABLE`
  when the session does not offer the wallet, and the sheet does not
  open. A second call while one is running throws `WALLET_UNAVAILABLE`
  and opens no second sheet.
- The payer closing the sheet throws `WALLET_CANCELLED`. Nothing is sent.
- The sheet asks for the billing name and address. The SDK sends the
  name with its whitespace collapsed and cut to 26 characters, and the
  billing country. A name under 3 characters fails with
  `INVALID_REQUEST`, `field` `payer.name` and
  `PesaStrings.errorWalletPayerName` as the message.
- The token is base64: Apple's `paymentData`, or Google's
  `tokenizationData.token`. The SDK never logs or keeps it, and leaves it
  out of `toString()` and of exception messages.
- A wallet card can still need 3-D Secure. The default `openChallenge`
  shows nothing. Google Pay cards without a device token (`PAN_ONLY`)
  always need 3-D Secure, so pass a real challenge opener, as for a card
  (`challengePresenter(...)`). Without one those payments end in
  `TIMEOUT`.
- `result` is the device's view, as for a card. Fulfil on the gateway's
  event only.

Google Pay (Android):

- The library adds `com.google.android.gms:play-services-wallet` and the
  manifest entry `com.google.android.gms.wallet.api.enabled`.
- The sheet's answer is tied to the activity you passed. If that
  activity is destroyed while the sheet is up (rotation without
  `configChanges`, process death), the answer is lost and `payWithWallet`
  throws `WALLET_UNAVAILABLE`. A new `GooglePaySheet` on the new activity
  can pay again.
- The sheet uses Google's `TEST` environment when the session says
  `TEST`, else `PRODUCTION`. Before you go live, Google must approve the
  app in the Google Pay & Wallet Console.
- `googlePayRequestJson(session)` gives the `PaymentDataRequest` the
  sheet sends, if you draw Google's button yourself.

Apple Pay (iOS):

- Create an Apple Pay merchant ID in your Apple developer account. Pass
  it to `ApplePaySheet(merchantId)`.
- Add the `com.apple.developer.in-app-payments` entitlement with that
  merchant ID to the app.
- The sheet shows one line, the merchant's display name (else the
  descriptor, else "Pesa"), for the session's amount. It takes Visa and
  Mastercard, as the session lists them.

The JVM target has no wallet. `walletSheet()` there is never available.
Wallets need Android or iOS.

## Language

The SDK ships four languages: `en`, `fr`, `fr-CA` and `zh-Hans`. All
strings are in `commonMain`, so iOS and KMP hosts get them too. The SDK
uses no Android resources.

The SDK picks the language in this order:

1. The `locale` that your app gives.
2. The session's `locale`. The merchant sets it on the intent.
3. The device language.
4. English.

Close tags are mapped: `fr-BE` gives `fr`, `zh` and `zh-Hant` give
`zh-Hans`. An unknown tag such as `de` goes to the next step.

```kotlin
val checkout = PesaCheckout(PesaCheckoutConfig(pins = pins, locale = "fr"))   // error messages
val formState = PesaCardFormState(session, locale = "fr")                     // the form
PesaCardForm(state = formState, nowYear = y, nowMonth = m)

Button(onClick = { pay() }) {
    Text(formState.payLabel(session.amount, session.currency))   // "Payer 2,00 £GB"
}
```

- Leave `locale` null to follow the session and then the device.
- `PesaCardForm(locale = ...)` overrides the language of one form.
- `LocalPesaStrings` gives the same strings to every Pesa composable
  below it.
- `PesaStrings.resolve(locale, session.locale)` gives the strings for your
  own screens. `formatAmount`, `payLabel` and `errorMessage` fill them.
- To change a sentence, copy a table:
  `PesaStrings.fr.copy(saveCard = "...")`.
- `CardValidation` uses English unless you pass `strings`.

Money uses the platform formatter (`java.text.NumberFormat` on Android
and the JVM, `NSNumberFormatter` on iOS) for the chosen language. The SDK
does not change its output. Known output for £2.00:

| Language | Output |
|---|---|
| `en`, `zh-Hans` | `£2.00` |
| `fr-CA` | `2,00 £` |
| `fr` | `2,00 £GB` |

In `fr` and `fr-CA` the space before the symbol is a no-break space
(U+00A0), not a narrow no-break space (U+202F). In `fr` the pound is
`£GB`. This is the CLDR data in the platform.

## Error codes

`PesaCheckoutException.code` is one of the codes below. `message` is in
the client's language and is safe to show. `gatewayMessage` is the
gateway's English sentence for support. It can be empty. `field` is the
request field the gateway refused, such as `payer.name`, or empty.

| Code | Meaning |
|---|---|
| `INVALID_CARD` | The card failed local validation, or the checkout service refused the card or the saved card. |
| `INVALID_REQUEST` | The checkout service refused the request. |
| `NOT_FOUND` | Unknown intent or wrong client secret. |
| `INTENT_CLOSED` | The intent is settled, cancelled or expired. |
| `ATTEMPT_IN_PROGRESS` | Another attempt is running on this intent. |
| `RATE_LIMITED` | Too many requests. Wait and retry. |
| `NETWORK` | Network error, including a pin mismatch. |
| `TIMEOUT` | No final state before the poll limit. |
| `SERVER` | The checkout service failed. |
| `WALLET_CANCELLED` | The payer closed the Apple Pay or Google Pay sheet. Nothing was charged. |
| `WALLET_UNAVAILABLE` | The session does not offer the wallet, this device cannot pay with it, or another wallet payment is running. |

## Certificate pins

A pin is the base64 SHA-256 of the SubjectPublicKeyInfo of the
`checkout.pesa.co` certificate. Get the current pin:

```
openssl s_client -connect checkout.pesa.co:443 -servername checkout.pesa.co </dev/null 2>/dev/null \
  | openssl x509 -pubkey -noout | openssl pkey -pubin -outform der \
  | openssl dgst -sha256 -binary | base64
```

Rules:

- Ship two pins: current and backup. Pesa publishes the pins with each
  release.
- An empty list turns pinning off. Use that only for development.

## How the SDK keeps card data safe

- It never logs, caches or copies the card number or the security code.
- It never shows a web view for card entry.
- It wipes the card after the request. `CardDetails.wipe()` runs in a
  `finally` block.
- `PesaSecureScreen` sets `FLAG_SECURE` on Android. On iOS, the app hides
  the fields on screenshot and background notifications.

## Fraud signals

- The SDK sends a device ID with each card payment. Pesa's fraud checks use
  it to count the cards tried from one device.
- The ID is a random UUID. The SDK makes it once and keeps it in the app's
  storage: `SharedPreferences` on Android, `NSUserDefaults` on iOS. The JVM
  target sends none.
- The ID names this install of the app. It is not a hardware ID or the
  advertising ID. It is not used to track the customer across apps.
  Removing the app removes it.
- On Android the SDK adds a `ContentProvider`,
  `PesaCheckoutInitProvider`, to get the application context. It serves no
  data.
- To send no device ID, set `PesaCheckoutConfig(fraudSignals = false)`.
  Pesa then has less data to stop card testing in your app.
- Google Play: declare "Device or other IDs", collected for fraud
  prevention, in the Data safety form. iOS: declare Identifiers > Device ID
  under App Privacy, and the `NSUserDefaults` reason `CA92.1` in the app's
  privacy manifest. Check both against the stores' current rules.

## For AI agents

Read [AGENTS.md](AGENTS.md). It has the integration steps in order and the
rules an agent must follow. A skill is in `skills/pesa-checkout-kotlin/`.

## Security

Read [SECURITY.md](SECURITY.md). Report vulnerabilities to
security@pesa.co. Do not open a public issue.

## Releasing

1. Move the Unreleased notes in `CHANGELOG.md`. The version comes from the
   tag.
2. Tag with an SSH key listed in `.github/allowed_signers`:
   `git tag -s vX.Y.Z -m "vX.Y.Z"`. Push the tag.
3. `release.yml` verifies the tag signature, runs the tests, and publishes
   `co.pesa:checkout` and `co.pesa:checkout-ui` (JVM, Android and iOS
   klibs) to Maven Central through the Central Portal. A maintainer then
   releases the deployment by hand in the portal.

Repository setup: secrets `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`,
`SIGNING_KEY`, `SIGNING_KEY_ID`, `SIGNING_PASSWORD`; `.github/allowed_signers`.

## Build

```
./gradlew :checkout:jvmTest :checkout:testDebugUnitTest      # unit tests (JVM + Android)
./gradlew :checkout:compileReleaseKotlinAndroid :checkout-ui:compileReleaseKotlinAndroid
./gradlew :checkout:linkReleaseFrameworkIosArm64              # macOS only
```

`./gradlew publishToMavenLocal -Pversion=X.Y.Z` publishes to `~/.m2` for a
local consumer. Without `-Pversion` the build is `0.3.0-SNAPSHOT`.

Properties: `-Pskip.android=true`, `-Pskip.ios=true`, `-Pskip.compose=true`
drop a target or the UI module on a machine without its toolchain. iOS
targets resolve on Linux but compile only on macOS.

Versions: Kotlin 2.1.21, AGP 8.9.2, Ktor 3.1.3, Compose Multiplatform
1.8.1, minSdk 24, compileSdk 35.

## License

MIT. See [LICENSE](LICENSE).
