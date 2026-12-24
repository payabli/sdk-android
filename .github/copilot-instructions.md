# Reviewing this repository

A multi-module Kotlin SDK for accepting card-present and card-not-present payments, plus a sample app that
demonstrates it.

## What each module is

| Module | What it is | Published |
|---|---|---|
| `:core` | Session, token and transport foundation. Depends on nothing first-party. | yes |
| `:payin` | Card-not-present: the clients, the submission holder and the Compose payment form. | yes |
| `:taptopay` | Card-present: attestation and the card reader. | yes |
| `:telemetry` | The SDK reporting on itself, brought by `:payin` and `:taptopay`. | yes |
| `:payabli-android` | Umbrella AAR over `:core`, `:payin`, `:taptopay` and `:telemetry`. | yes |
| `:payabli-bom` | Version constraints. | yes |
| `:testutils` | Test doubles. Only the other modules' tests depend on it. | **no** |
| `:example` | The sample app. Not shipped, not depended on by anything. | **no** |
| `build-logic` | Convention plugins. | no |

## `:example` is sample code, and its job is to be read

Everything under `example/` exists to show an integrator how to call the SDK and to give us something to run
the SDK against on a real device. It is not a product, it has no users, and no one depends on it.

**Held exactly as high as the SDK:** correctness, and anything touching payment data. A sample is copied, so
a mistake in it propagates. Logging a PAN, mishandling an idempotency key, or a state machine that can
strand a payment are all real findings here.

**Not what it is for:** breadth of abstraction, extensibility, configurability, production hardening for
conditions a demo cannot meet, or defences against inputs only its own code produces. A demo screen that
does the one thing it demonstrates, directly, is finished.

**Already treated as a sample by the analysis:** `sonar-project.properties` does not list `:example` as a
module, so the sample app has no Sonar issues or coverage. CI still builds, tests, lints and formats it.

## Conventions that are deliberate

These are settled decisions. A finding that amounts to reversing one is not a finding.

- **Platform-native only.** `HttpURLConnection`, Keystore and `javax.crypto`, `kotlinx.serialization`,
  `kotlinx.coroutines`, Compose. No third-party HTTP client, crypto engine, DI framework, reflection-based
  JSON mapper or logging framework. Proposals to adopt one are out of scope by policy, not by oversight.
- **A capability module never depends on a sibling capability.** The umbrella re-exports every capability
  module, so taking `sdk-android` takes the card reader.
- **`minSdk` is per module.** `:taptopay` is 31 because its card reader dependency requires it, and
  `:payabli-android` and `:example` are 31 because they link it. The other library modules are 23, and
  raising them to match is not an improvement.
- **`@RestrictTo(LIBRARY_GROUP)` is chosen.** It is for what a capability module needs and an app must not
  have. These declarations compile as public, so "it is public, so it is API" is not a finding. A suggestion
  to remove the annotation widens the contract.
- **The public interface is recorded in `api/release.txt`** in `:core`, `:payin`, `:taptopay` and
  `:telemetry`. A change to a public declaration regenerates it in the same pull request, and CI fails when
  the two differ.
- **The payment form takes its colours, type and shapes from the host's `MaterialTheme`.** A literal colour,
  text style or shape that the form is drawn with is a defect; the absence of one is not. The fill of an icon
  path in `PayInIcons` is not one, because the tint replaces it. The theme has no spacing role, so the default
  gaps are in `PayInFormSpacing`.
- **A test that a run can't answer is excluded, not skipped**, so a skip in an automated run still means
  something. `@ManualDeviceTest` marks a test that needs hardware, a throttled link or live credentials, and
  each one states its reason. CI excludes the annotation with `notAnnotation`. The `:payin` and `:taptopay`
  build files also exclude their live tests by class name, with `notClass`.
- **Card numbers, security codes and account numbers are held in `SensitiveDigits`**, a buffer the SDK
  overwrites after use, because a `String` can't be overwritten. A new long-lived `String` copy of one is a
  defect. The app's own `String` is outside the SDK's control.
- **Nothing logs a PAN, token, CVV, expiry, cardholder name or account number**, at any level. Logged values
  go through `LogField`: `safe` emits a value only when its field name is on the allowlist, `redacted` never
  emits it, and `lastFour` keeps the last four characters of an identifier, never of a field named above.
- **Comments state what is hard to change safely** — a security boundary, a wire contract, a concurrency
  rule, a platform quirk that fails without naming its cause — and the line that says what a declaration is.
  Most code carries none, deliberately. A request for more prose is usually a request for something that
  will drift out of step with the code.

## What is most useful in a review

- A claim in a comment or KDoc that the code under it no longer supports.
- A public API whose stated contract does not hold on some path, especially one that returns null or throws
  where the documentation promises otherwise.
- A state machine that can reach a state nothing recovers from.
- Anything that widens what a published artifact exposes.
- A test that would still pass with the behaviour it names removed.
