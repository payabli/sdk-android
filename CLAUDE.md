# CLAUDE.md

Guidance for LLM-based coding agents working in this repository.

The public surface (types, the state model, the error taxonomy, storage and wire behaviour) is a published
contract. A change to it is decided and recorded before it is written, outside this repository, and lands in
a pull request of its own. A pull request here does not restate how that decision was coordinated.

## Commands

- `./gradlew assembleDebug` - Build all modules
- `./gradlew :MODULE:assembleRelease` - Single module (e.g. `:core`, `:taptopay`)
- `./gradlew test` - All unit tests
- `./gradlew :MODULE:testDebugUnitTest` - Single module unit tests
- `./gradlew connectedAndroidTest` - Instrumentation tests (requires device). **Per-PR CI runs `:core`'s and
  `:payin`'s**, through their coverage task rather than this one; the nightly runs those plus `:example`'s.
  Both append
  `-Pandroid.testInstrumentationRunnerArguments.notAnnotation=com.payabli.sdk.core.ManualDeviceTest,com.payabli.sdk.payin.ManualDeviceTest`.
  Both annotations are named because there is one per module; a command naming one leaves the other module's
  manual tier running. See **Testing** for why, and for the command that runs the excluded tier
- `./gradlew :MODULE:createDebugAndroidTestCoverageReport -Ppayabli.instrumentedCoverage=true` - Instrumented
  coverage, and it runs the connected tests itself.
  `build/reports/coverage/androidTest/debug/connected/report.xml`; the analysis reads it beside the unit
  report. **The property is required and the task does not exist without it**: it instruments the `debug`
  build type, which is the variant `:example` links, so leaving it on put JaCoCo through the sample's dex
  merge until that ran out of heap in CI. `build-logic` carries the reasoning
- `./gradlew ktlintCheck` - Formatting
- `./gradlew ktlintFormat --no-configuration-cache` - Fix formatting (the flag is required)
- `./gradlew lint` - Android Lint
- `./gradlew createDebugUnitTestCoverageReport` - Coverage, `build/reports/coverage/test/debug/report.xml`
- `./gradlew publishToMavenLocal` - Exercise the publish convention

**Setup**: three things a fresh clone lacks, in the order they break. `ANDROID_HOME`, or `sdk.dir` in the gitignored `local.properties`. Then `payabli.maven.user` and `payabli.maven.password` in `~/.gradle/gradle.properties` (never in this repo) for the card reader repository that `:taptopay` resolves from; a maintainer supplies the pair, and the one to ask for is the release identity, which is what every build reads `/maven` with. Only `:taptopay` needs it, and the build says so if it is missing. Then, for the attestation tests that make a real Play Integrity request, `payabli.cloudProjectNumber` in the same file: a Google Cloud project number with the Play Integrity API enabled, which a maintainer can supply. It is **not a secret** — every app shipping Play Integrity carries its project number in the binary — but it is environment-scoped and it is the shared daily quota target, so it is configured rather than hard-coded; `taptopay/build.gradle.kts` carries the full reasoning. Without it, `PlayIntegrityRealProjectTest` is filtered out of the run and everything else is unaffected.

**When to run which**, because running everything at every step costs more than it catches:

| Moment | Run |
|---|---|
| after an edit | `./gradlew test` — the whole unit suite, every module |
| before a commit | add `ktlintCheck` |
| before a push | add `lint` and `assembleAndroidTest`, and add `.github/scripts/tests/verify.py` and `sabotage.py` **only if `.github/` changed** |

**`test` does not compile `src/androidTest`, and neither does `lint`.** So a change to a shared type can
leave every instrumented source set uncompilable while all three of those pass, and the first thing to say so
is CI. `assembleAndroidTest` is the cheap check: it compiles every instrumented variant. It needs no device.

The unit suite is not the expensive part: every module's tests run in about 25 seconds and a fix that broke a
sibling module is exactly what they catch, so run them freely. `lint` is roughly four times that and belongs
once, before a push — not droppable, though, since it has caught a `NoSuchMethodError` no emulator surfaced.
The Python harness takes two minutes and reads `.github/**` and the workflows only, which is the same
condition `scripts.yml`'s path filter already encodes, so a Kotlin-only change buys nothing by running it.

Two things not to reach for. `--rerun-tasks` to force a re-run discards every task's state including
compilation; `--rerun` on the one test task does the same job, and changed inputs invalidate without either.
And `org.gradle.parallel` stays unset deliberately — `ci.yml` records the coverage worker race that made it
unsafe — so each invocation pays its own configuration cost and fewer, larger commands beat more, cheaper
ones.

**Work tracking**: Linear, Platform team, project `Android SDK`, `Android -` title prefix.

## Code quality

- **Format**: `./gradlew ktlintCheck`, and `./gradlew ktlintFormat --no-configuration-cache` to fix it.
- ktlint style rules live in `.editorconfig`. `kotlin.code.style=official`; configuration cache is on, so avoid build logic that reads mutable state at execution time.
- **Lint**: `./gradlew lint`, Android Lint, once before a push (see **When to run which** above).
- Static analysis is `sonar.yml`, the standalone scanner over `sonar-project.properties` and the reports CI uploads; it runs from main on `workflow_run`, so a branch cannot change it
- Never log a PAN, token, CVV, expiry, cardholder name or account number. Sensitive input uses a zeroizable buffer overwritten after encryption, never an immutable `String`.
- **A `toString()` is a second route out for anything the logger redacts.** A `data class` synthesizes one over every property, and it reaches assertion failures, exception messages and crash reports without passing through the logger. A type holding an instrument value, an account number or an identifier declares its own. `copy()` is the same hole, since it hands out a second reference to a buffer the original still intends to overwrite.
- **`internal` is a public, name-mangled method on the JVM.** A Java consumer can call an internal accessor that the public Kotlin surface does not offer, so an accessor returning sensitive digits needs `@JvmSynthetic` and not only `internal`.
- **A decoder exception quotes what it rejected.** `SerializationException.message` carries an excerpt of the input, so attaching it as the `cause` of a redacted exception puts that excerpt in every crash report that walks the chain. Keep the code and drop the cause.

## Architecture

Multi-module Kotlin SDK for card-present and card-not-present payment acceptance.

**Core**: `:core` (`com.payabli.sdk.core`), session, token and transport foundation. Depends on nothing first-party; everything else depends on it.
**Capabilities**: `:taptopay` (card-present) · `:payin` (card-not-present)
**Reporting**: `:telemetry`, which `:payin` and `:taptopay` depend on, so every payment artifact brings it
**Aggregate**: `:payabli-android` (umbrella AAR: `:core` + `:payin` + `:taptopay` + `:telemetry`) · `:payabli-bom` (version constraints)
**Infra**: `:example` (sample app, `com.payabli.example.app`; see `example/README.md`), `build-logic` (convention plugins)

**Key Patterns**

- A capability module depends on `:core` and **never** on a sibling capability. The umbrella re-exports every capability module, `:taptopay` included, so taking `sdk-android` takes the card reader.
- `:payin` ships the Compose payment form and is the only library module with Compose, so the umbrella carries the Compose runtime. Its public composables need `api` dependencies: `implementation` would leave an integrator unable to call them. The form takes its colours, type and shapes from the host's `MaterialTheme` and names none of its own; a literal colour or size anywhere in `payin/ui` is a defect.
- `minSdk` is **per module, not global**: `:taptopay` is **31**, required by the card reader dependency, and an app linking it must also be 31 or higher. `:payabli-android` is **31** because it re-exports `:taptopay`. The card-not-present modules are **23** and stay there. `:example` is **31**, and publishes nothing. Its `cardPresent` variant links `:taptopay`, so it takes that floor, and its `cardNotPresent` variant links no reader and needs no reader credential; 24 is the floor it would otherwise have, because its debug build reaches the local token server over cleartext and a network security config, which is the only way to permit that for two addresses instead of for everything, is ignored below 24.
- **`:taptopay` is 64-bit only, and nothing declares it.** The card reader pulls `magiccube`, whose AAR carries exactly one native library — `jni/arm64-v8a/libmc3.so`, with no 32-bit build. What that means for an `armeabi-v7a`-only handset depends on the rest of the APK, and both outcomes have been measured. An APK whose only native libraries come from `:taptopay` does not install at all: the install fails with `INSTALL_FAILED_NO_MATCHING_ABIS` before any code runs, which names the ABI but not the dependency that caused it, measured on an SM-A136U1 (`ro.product.cpu.abilist=armeabi-v7a,armeabi`). An APK that carries a 32-bit library from anything else installs and runs, and only card-present fails: `:example` is in that position, because `androidx.graphics.path` ships `lib/armeabi-v7a/`, which is readable from the built APK. So the install outcome is a property of the whole artifact rather than of this module, and the reader is unavailable either way. This is a vendor constraint like the API 31 floor, it is not expressed in any manifest or Gradle setting, and it means such a device cannot run this module's instrumented tests at all — a stated skip on the bench, not a failure to chase.
- **An app linking `:taptopay` has to unpack the card reader's native library, and this module cannot do it for the app.** The vendor's signing and onboarding step refuses an APK whose `libmc3.so` is page-mapped from the archive rather than extracted at install. AGP has defaulted `android:extractNativeLibs` to `false` since 4.2, so a build that sets nothing is refused. The application module sets `packaging { jniLibs { useLegacyPackaging = true } }`, which is what puts the attribute on the merged manifest; `:example` does. **Declaring it in this module's manifest does nothing** — measured on the built APK: AGP resolves the attribute at packaging time from the application module's value, and overwrote a library-supplied `true` with `false`. So it is an integrator requirement rather than something the AAR can carry, and an app that omits it builds and installs perfectly well: the only symptom is the artifact being rejected when it is submitted for signing.
- **The SDK carries two environments, and a build adds the rest.** `PayabliEnvironment` is a class with a
  private constructor holding `SANDBOX` and `PRODUCTION`; `entries` is those two plus a list generated from
  `payabli.sdk.extraEnvironments`, empty in a checkout. The setting **appends** and can do nothing else, the
  generator refuses anything that is not an https `payabli.com` origin with no path, and `payabli.publish`
  fails every publish task while it is set, so no released artifact can carry one. A machine that needs
  another environment puts the setting in `~/.gradle/gradle.properties`, beside `payabli.maven.*` and
  `payabli.cloudProjectNumber`, which reaches every worktree and leaves nothing modified in any of them;
  `scripts/toolchain.sh` reports it as an advisory row. `:example` appends to its own two the same way,
  through `payabli.demo.extraEnvironments`, and a name the SDK was not built with is dropped rather than
  shown resolving to nothing. **This is why an origin is never written into a workflow**:
  `live-flows.yml` takes an `api-origin` input, `live-qa.yml` supplies it from a repository variable, and one
  value configures the SDK, the sample app and the token server's allow-list so no two of them can disagree
  about where a run is pointed.
- Kotlin compiles through AGP's built-in Kotlin support (AGP 9.2.1, Kotlin 2.2.10, Gradle 9.4.1, daemon JVM 21). There is no `org.jetbrains.kotlin.android` plugin and none should be added.
- Platform-native only: `HttpURLConnection`, Keystore and `javax.crypto`, `kotlinx.serialization`, `kotlinx.coroutines`, Compose. No third-party HTTP client, crypto engine, DI framework, reflection-based JSON mapper or logging framework.
- Convention plugins in `build-logic` carry shared config: `payabli.publish` for publishing, `payabli.quality` for formatting and coverage. Prefer extending those over per-module blocks.
- Dependencies come from `gradle/libs.versions.toml` only. Plugin versions used by `build-logic` are declared there too and pinned again in `build-logic/build.gradle.kts`; keep the two in sync.
- **Catch the narrowest type the surrounding layer already catches.** `runCatching` catches `Throwable`, so a linkage error or a programming mistake becomes whatever recoverable state the failure branch returns; there is no `catch` clause for a static analyzer to flag either. Catching `IllegalArgumentException` where `SerializationException` is meant turns an unrelated argument error into a store reset. And a platform failure outside the supertype being caught escapes the taxonomy entirely: `KeyGenerator.generateKey()` raises `ProviderException`, which is not a `GeneralSecurityException`.
- **A lock is keyed by what it protects, not by the object holding it.** A `Mutex` held as a property serializes callers that share that instance, and a factory can hand out several instances over one backing file, so two of them read the old map and each writes its own. Key it by the resolved path. Separately, `get` under a lock followed by `set` under the same lock is two critical sections and another caller runs between them: a read whose value must still hold when the write lands is one critical section, and a delete carries the value it expects so a stale caller cannot remove a newer record.
- **Cancellation must not leave shared state wedged.** `Mutex.withLock` honours an already-cancelled job, so a cancellation arriving while suspended behind the lock throws before the state is committed or the deferred completed, and every later reader awaits a claim with no owner. Commit and complete under `NonCancellable`. Release the claim for anything thrown, not only for `Exception`: an `Error` on a path that only releases for `Exception` leaves the deferred permanently incomplete.
- **A blocking `HttpURLConnection` call is not interrupted by cancellation or `withTimeout`.** Neither `outputStream` nor `readBytes()` observes the coroutine, so a slow-drip response keeps resetting the socket read timeout and outlives the deadline. A test that asserts only the eventual exception after the server finally responds passes without exercising any of this.
- **A public knob that nothing reads is a defect, not a placeholder.** An integrator sets it, nothing changes, and they cannot tell whether the fault is theirs. The same applies to a type whose only callers are tests: the build is green because the tests are the callers, and no host can reach the capability. Ask what call from a host app, against the published artifacts alone, reaches it.
- **A value written by hand in two places drifts.** Prefer one definition the other sites read. Where a mirror is unavoidable, the commit that changes the source changes every mirror, and something fails when they disagree. Match a mirrored enum by name or an explicit map, never by indexing on the raw value, so an unknown value is a handled case instead of a read past the end.
- **Compose:** `@Immutable` on a type holding a caller-supplied `List`, `Set` or `Map` is a promise Compose acts on, and it may skip the update entirely when the caller mutates the collection it passed in. A button disabled through state is not a single-flight guard, because a second tap lands before the recomposition; guard the submit synchronously. A `clickable` row sized to its text is below the 48dp touch target at normal font scale. `AnimatedVisibility` removes its content from the semantics tree while hidden, which takes a result message and its action away from a screen reader. A label that is a sibling of its control is announced as an unlabelled control; put it in the control's semantics. **In a test, `hasText` searches `InputText` as well as `EditableText`, and `InputText` is the raw input, which bypasses the visual transformation**: an assertion that a masked field now shows its digits matches one still drawn as bullets, and passes with the reveal control replaced by an empty lambda. Match `EditableText`, and assert both sides of the change, since only the pair separates a transformation that lifted from one that was never applied. **A composition body runs more than once**, so appending to a collection from inside `setContent` grows it on every recomposition and fails a count on something other than its subject; assign by key, which is idempotent however often the body runs.
- **A money-moving request needs an idempotency key that outlives the process.** Rotate it only on a definitive accepted or refused response. A timeout, a decode failure or a cancellation after the request left may mean the charge landed, so reusing the key is what makes the retry safe. A key generated in state that is rebuilt after process death is a new key for the same attempt, and the retry charges again.

## Testing

**No test mints its own token, and a token that reaches a real service comes from the local token server.**
A client id and secret belong to `example-server`, which is the only thing in the repository that holds one,
and nothing on a device or in a test process ever does. Three tiers reach a real service and all three obey
it:
`PayInLiveFlowsInstrumentedTest` posts to the server's `/payabli/exchange-token`, `:taptopay`'s
`LocalTokenServer` gets `/payabli/access-token`, and `:example`'s `SampleWalkthroughTest` fetches nothing
itself and points the sample app at the server so the production path does it.

Two paths keep this true by construction rather than by discipline, one per pair of tiers. `:payin` and
`:example` share `LiveTestSettings`, which can forward `environment`, `entryPoint` and `tokenHost` and
nothing else. `:taptopay` does not use it: `taptopay/build.gradle.kts:41` forwards `tokenEndpoint` alone, as
a Gradle property with no environment fallback, and `LiveRunSettings` reads that plus an entry and an
environment. Neither path has a slot a credential could travel in. `verify.py` enforces the CI half,
refusing a workflow that hands a client credential to any step but the one running `server.mjs`, and
`sabotage.py` proves those checks fail when someone does. What neither of them catches is a credential
written into a Kotlin test by hand, which is why the rule is here.

Read both halves as written. *Mints*: `ActivationCodeMinter` calls the real service with a bearer it is
**given**, which is the boundary working rather than an exception to it. And *reaches a real service*: a unit
test holding `accessToken = "initial-token"` is asserting on a value, not authenticating with one, and there
are eighteen such literals. Widening this to every token any test holds would describe a rule the suite does
not follow and never should.

**Setup and teardown must not swallow their own failures.** A cleanup that catches and continues lets the
suite run against state the previous run left behind, and the result is a green suite that proves nothing
about a fresh device. Let cleanup failures fail the test.

**A test is known to test something once it has been seen red.** Break the behaviour it names, watch it
fail, revert. The shapes that pass without their subject: an assertion that only checks the line
executed; a hand-maintained list asserted against itself, where adding an entry to neither side leaves
the test green; an assertion that exercises only the success path when the guarantee lives in `finally`,
which needs an injected throw; and an assertion that passes on the emulator's default answer and so never
reaches the branch under test.

- Unit tests in `src/test`, instrumented in `src/androidTest` (JUnit4, Espresso). `:core`'s network,
  error-mapping and logging layers are covered; the other modules are still template-only.
- `LoopbackServer` is a real HTTP server on `java.net.ServerSocket`, so transport tests exercise
  `HttpURLConnection` itself rather than a stub. It uses no `com.sun.*` package, so it runs in both test
  source sets.
- **`src/sharedTest/java` is compiled into both `test` and `androidTest`**, wired in `core/build.gradle.kts`,
  and holds `LoopbackServer` with the fixtures it needs (`TestAuth`, `RecordingLogSink`). Add to `kotlin`
  srcDirs, not `java`: AGP's built-in Kotlin keeps its own source directories and `java` alone leaves `.kt`
  files out of the compilation. This is not a stand-in for a fixtures module and cannot become one: `LogSink`
  and `DefaultSdkLogger` are `internal`, and only compilations of `:core` itself see those. Moving these
  fixtures to a sibling module or to AGP `testFixtures` would mean widening a published security SDK's API to
  suit a test layout. Do not re-propose it. A separate cross-module fixtures module is a
  different thing and still does not exist.
- Two transport behaviours cannot be shown on the JVM, and both are now covered on-device in
  `PayabliServiceInstrumentedTest`: transparent gzip and `PATCH` acceptance. **"Cancellation unblocking a
  blocked read" used to be listed here and was wrong.** Measured, `disconnect()` from another thread unblocks
  a parked `HttpURLConnection` read of the status line and headers on this JVM within about two milliseconds,
  and the whole-call timeout tests assert exactly that. During a body read it waits for the read instead. The
  entry was not describing a platform limit; it was shielding a defect from scrutiny, since the teardown had
  never fired at all. Before adding a behaviour to this list, measure it.
- **A wall-clock assertion on an emulator is asserted over attempts, never once.** The call-budget claim is
  the only one here that can only be shown by elapsed time, and on the nightly's emulator that measurement
  is not reliable: under CPU load the same working cut-off landed at 591ms, 1195ms and 1230ms across 40 runs,
  and once turned a nightly red at 1115ms against a 500ms bound. In 6 more of those runs the deadline expired
  before the request reached the server, which is not a cut-off out of a stall either. So
  `assertTheCallBudgetCutsTheCallOutOfTheStall` offers the cut-off three attempts, passes on the first that
  lands, discards an attempt that never put a call in flight, and reports every number plus an unbudgeted
  control when none of them does. A deadline that has stopped firing is late on all three, which is what the
  count is chosen to keep red. Do not answer a timing flake by widening the bound: a bound loose enough for a
  starved machine is loose enough to pass a broken deadline, which is how this test was once green while the
  teardown had never fired.
- **A `platform` package is the instrumented tier, and the boundary is structural rather than a list.** A file
  belongs there when it calls an Android API with no JVM implementation — Keystore, `android.util.*`, a
  `Context`. Nothing else does: "hard to test" is not a reason to move a file, and moving one to quiet a
  coverage number is how the boundary stops meaning anything. `**/platform/**` is in
  `sonar.coverage.exclusions`, coverage only, so those files still get issue detection; their tests live in
  the mirroring package under `src/androidTest`. This exists because Sonar gates **introduced** code:
  `:core`'s module total read 81.5% line while the same commit measured 41% on its new lines, because
  `KeystoreValueCipher` was 121 of 261 measured units and unreachable from any unit test. Read both numbers,
  not one.
  - **The reason it stays excluded is now narrower than "no unit test reaches it".** The analysis reads the
    instrumented tier, so that alone would argue for including it. What keeps it out is that part of what
    covers `platform` is hardware the emulator job does not have: the two secure-element tests carry
    `@ManualDeviceTest` and no automated run executes them. Measured on a handset with that tier excluded,
    exactly as the job runs it, `:core`'s `platform` packages read 72.0% line.
  - **`**/sdk/payin/ui/**` was on that list and is not any more.** A composable needs a device, and the
    emulator is one, so nothing in the form needs hardware the job lacks. The rule also never covered what it
    claimed to: `PayabliPayInForm` sits outside `ui`, so 11 of its lines counted against the gate while the
    exclusion said the UI was handled.
- **Three test tiers, and the third is excluded from CI rather than skipped.** JVM unit tests; instrumented
  tests the nightly runs on an emulator; and `@ManualDeviceTest`, which that job cannot answer. The bar is what
  the nightly provisions, not what an emulator can do in principle, so the tier holds several reasons rather
  than one. Across the two modules that job runs: two of `:core`'s need a secure element, which an emulator's
  software-backed Keystore fails outright; a third needs a throttled link the job does not start, and passes
  on an emulator once it has one; and `:payin`'s needs client credentials no repository holds. Only the
  secure-element pair is permanent, and each test states its own reason at its declaration. `:taptopay` is out
  of the job's reach for a different reason again, and is covered below. The exclusion is
  `notAnnotation`, verified to leave `skipped="0"` in the results XML with the manual tests absent from it
  entirely. An `@Ignore` or an `Assume` would report a standing skip in Slack every night, and a permanent
  skip cannot be told apart from a regression that started skipping.

  **There is one of that annotation per module, and a command has to name every module it covers.** An
  `androidTest` source set is invisible to another module's, so each declares its own:
  `com.payabli.sdk.core.ManualDeviceTest`, `com.payabli.sdk.payin.ManualDeviceTest` and
  `com.payabli.sdk.taptopay.ManualDeviceTest`. `notAnnotation` takes a **comma-separated list**, so one
  argument covers several modules, and naming one of them leaves the others' manual tiers running. The
  nightly names `:core`'s and `:payin`'s in a single argument for that reason. Measured twice: the runner
  splits the value on commas, and a nightly command carrying both excluded both, where dropping to one would
  have run `:core`'s hardware tier on the emulator and failed it.

  **In `:taptopay` the annotation is not what enforces the exclusion.** A command-line `notAnnotation`
  overwrites what the Gradle DSL sets, so that module excludes its live tier by `notClass`, by name, in
  `taptopay/build.gradle.kts`. Renaming or moving one of those classes silently re-enables it. The live tier
  additionally needs a paypoint and a reachable token server, and is filtered out entirely without them.

  The two rules are not in tension: a command-line value replaces the DSL's for **the same key**, which is
  why `:taptopay` cannot rely on the annotation, while different keys merge, which is why the nightly's
  `notAnnotation` leaves `:payin`'s `notClass` exclusions standing.

  ```bash
  # Only the manual tier, against a wired phone. ANDROID_SERIAL matters when an emulator is also attached.
  ANDROID_SERIAL=<serial> ./gradlew :core:connectedAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.annotation=com.payabli.sdk.core.ManualDeviceTest
  ```

  Put a test there only when the nightly cannot answer the question, which is a bar about what that job
  provisions rather than what an emulator can do. Two of `:core`'s assert the storage and device keys are in
  secure hardware at the device's best level, which on an emulator fails with `SECURITY_LEVEL_SOFTWARE`:
  excluding those is load-bearing, not housekeeping. The third, the slow-link check, passes on an emulator and
  is parked only because the job starts no throttled broker, so it says at its own declaration that it is on
  borrowed time. A test parked for a provisioning gap has to, or the tier quietly becomes a place tests go to
  stop running.

  **A test that needs credentials is gated twice, and the second gate is the one that keeps the counts honest.**
  `PayInLiveFlowsInstrumentedTest` sends real requests, so `payin/build.gradle.kts` excludes it **by name**
  unless three `payabli.liveTest.*` Gradle properties are set, and the annotation marks the tier. **None of
  the three is a credential**: they are `environment`, `entryPoint` and `tokenHost`, and the client secret
  belongs to the token server the test reaches rather than to the device. Nothing about an environment is
  committed. Follow that pattern for anything else in this position: a property, a named exclusion when it is
  absent, and no skip.

  ```bash
  ANDROID_SERIAL=<serial> ./gradlew :payin:connectedDebugAndroidTest \
    -Ppayabli.liveTest.environment=<name> -Ppayabli.liveTest.entryPoint=<entry> \
    -Ppayabli.liveTest.tokenHost=<host:port> \
    -Pandroid.testInstrumentationRunnerArguments.annotation=com.payabli.sdk.payin.ManualDeviceTest
  ```

  One environment per invocation, because the SDK installs one session per process and the environment is one of
  the values it compares, so naming a second one is refused. A fresh token is not: a token is a credential rather
  than an identity and is not compared at all. The tier covers
  what the public flow reaches; charging an already-stored method is not in it, because `PayInFormInstrument`
  builds only `Card` and `BankAccount` from a form.
- **`KeyPermanentlyInvalidatedException` is handled defensively, not reachably, and there is no manual
  procedure for it.** An earlier version of this file described one: write a value, change a credential, read
  it back. That cannot work. The storage key deliberately omits `setUserAuthenticationRequired`, because the
  refresh secret is read during background refresh with nobody present, so enrollment and lockscreen changes
  do not invalidate it. The manual tier also deletes key and file in `tearDown`, so nothing would survive the
  credential change anyway. What **is** covered, on an emulator, is both reachable lost-key outcomes: a
  deleted alias reports `KeyInvalidated` and clears the store, a replaced alias reports `ValueUnreadable` for
  the entry read. Do not reintroduce the credential-change instruction.
- Two traps in the instrumented setup, both of which fail in a way that does not name its cause.
  `androidx.test.ext:junit` does **not** bring `androidx.test:runner`, so without it the test APK installs and
  dies with `ClassNotFoundException` on `AndroidJUnitRunner` before any test runs. And the harness pins
  `127.0.0.1` rather than `InetAddress.getLoopbackAddress()`, which answers `::1` on an emulator: an
  unbracketed IPv6 literal is not a URL authority, so the base URL parses to no host and every instrumented
  test fails as invalid configuration while every unit test still passes.
- **Per-PR CI runs `:core`'s and `:payin`'s instrumented tests on an emulator, and no others.** The
  `instrumented` job in `ci.yml` runs their `createDebugAndroidTestCoverageReport` behind
  `-Ppayabli.instrumentedCoverage=true`, which runs the connected tests itself, and hands the coverage to the
  `sonar` job as an artifact. That property is off everywhere else on purpose: the instrumentation lands in
  the `debug` variant `:example` links, and it cost that module's dex merge more heap than CI's daemon has. That job holds no secret, which is
  what allows the third-party emulator action in it; `sonar` holds the card reader credential and `SONAR_TOKEN`, so the
  emulator cannot run there and the coverage cannot be produced in place. It runs for forks too, since it
  needs nothing they cannot have.
  - **`:taptopay` and `:example` are absent, for two different reasons.** Building `:taptopay` resolves the
    card reader from a credentialed repository, so including it would hand that credential to that action, and
    `enableAndroidTestCoverage` is turned off at its own declaration. `:example` is `isSkipProject` in the analysis, so its coverage is read by nothing.
    `:example`'s tests still run in the nightly. `:taptopay`'s run in no automated job at all.
  - A regression in the manual tier's device-only behaviours still will not turn a pull request red: that
    tier is excluded by `notAnnotation`, naming both modules' annotations.
- Card-present paths need a physical device or mocks rather than an emulator.
- **Attestation runs on an emulator and has no manual tier, both of which were measured.** Attestation lives
  in `:taptopay`, not `:core`: the platform verdict gates arming the card reader, and keeping it there is
  what keeps Play services off the umbrella AAR. Against a real cloud project with the API enabled, both
  request shapes returned **a token** on a `google_apis_playstore` emulator (API 37) and on three phones
  from two manufacturers, spanning API 33 to 36, all debug-signed and adb-installed.
  `UNRECOGNIZED_VERSION` and `UNLICENSED` are verdict values inside the token, not reasons the call fails.
  Hardware and a Play-Store emulator agreed at every client-observable level, so a manual tier can ask
  nothing the emulator tier cannot, and there is none. Reading verdict *contents* needs a server-side decode
  through the same cloud project.
- **The attestation instrumented tier does not run in the nightly, and the blocker is a credential, not
  hardware.** Building `:taptopay` resolves the card reader from a credentialed repository, so running
  its instrumented tests in the nightly would hand that credential to the third-party emulator action, which is
  the exposure the job split exists to prevent.

## CI

`.github/workflows/ci.yml`, on push and pull request to `main`, `release/**` and `hotfix/**`. The jobs that matter here:

- **build** - the modules that need no credentials. Runs for everyone, forks included.
- **card-present** - `:taptopay`. It reads the card reader credential from an environment: `ci-pull-request` on a pull request and `ci-protected` on a push. Skipped on pull requests from forks and from Dependabot.
- **sonar** is not here: `sonar.yml` runs on `workflow_run` from main's copy, in the `ci-protected` environment, and reads the reports and classes `build`, `card-present` and `instrumented` upload.

`.github/workflows/nightly.yml`, on schedule and manual dispatch only, never on a pull request and not a
required check. Four jobs, and the split is a security boundary rather than organisation: the third-party
emulator action runs only in a job that holds no secret and takes nothing from a job that does.

- **nightly** - every unit test that needs no credential, plus `:core`'s and `:payin`'s instrumented tests on
  an emulator. Runs the one third-party action in the repository and holds no secret. Packs its results into
  an artifact.
- **card-present** - `:taptopay`'s and `:example`'s unit tests, holding the card reader credential on one
  step. Runs no third-party action, and every action in it is pinned to a commit. Packs its results too.
- **verdict** - `needs` both, unpacks their results, runs `.github/scripts/nightly_report.py` with the full
  git history, uploads the facts and the `nightly-reports` artifact, and fails the run if a suite failed. So
  the run result never depends on the reporting job.
- **report** - `needs: verdict`, holds the bot token, runs nothing third-party. Posts a summary to
  `#mobile-sdk-nightly-build` and the failure detail in that message's thread. `if: ${{ !cancelled() }}`
  rather than `always()`, so a test job that timed out is still announced while a run superseded by
  `cancel-in-progress` stays quiet.

`verdict` and `report` talk through a `nightly-facts` artifact: `nightly_report.py` parses the JUnit XML and
writes the facts, the verdict and the stack traces (to the job summary, which is what Slack links; a trace
over 4000 characters is trimmed in the middle and the unabridged JUnit XML stays in the `nightly-reports`
artifact); `.github/scripts/nightly_slack.py` renders and posts them. The verdict is decided in the job that
gates on it, so the run and the notification cannot disagree. Each test job's results cross as one archive
built by `.github/scripts/pack_results.sh`, because a glob upload roots the paths at whatever the matched
files share.

`verify.py`'s W12 holds the security half by structure: the emulator job never mentions the secrets context,
needs no job that does and downloads no artifact, and every job that mentions it pins every action. It used
to scan expressions for ways of reaching a secret, and review kept finding another; the job graph is the part
that can be checked completely.

**Both scripts are covered by `.github/scripts/tests/`, which needs only `python3` and `git`.** `verify.py`
drives the collector as a subprocess inside a synthetic git repository, which is what
`git` is for, and the poster in-process against a fake Slack on loopback; `sabotage.py` breaks each claimed
behaviour in turn and confirms a check goes red, rewriting copies in a scratch directory rather than the
files in the tree, so it is safe to interrupt. No third-party Python package is involved.
`.github/workflows/scripts.yml` runs both, and only when `.github/scripts/**` or that workflow itself
changes, so an ordinary pull request pays nothing for it. An edit that moves a sabotage anchor turns that
workflow red until the anchor is re-pointed in the same change; that is the safeguard working, not a flake.
Read the README there before adding a check, because each of the four disciplines it lists exists because
its absence produced a false pass. It is also the cheap place to check a change to either script: a
scheduled run never fires from a feature branch, and while `nightly.yml` can be dispatched at one, that runs
the whole emulator suite and posts to the channel.

**The live flows post only on failure too, and each environment arms its own alarm.** They used to post on
green, and those two daily messages were their liveness signal; going quiet needed the switch to replace it.
The marker is `live-liveness:<platform>:<environment>`, which shares no substring with the nightly's
`nightly-liveness:<platform>` — the sweep matches markers as substrings, so one containing another would let
a run delete an alarm that is not its own. qa and sandbox arm separately on purpose: sandbox stopping while
qa keeps running still raises something. `verify.py` L9 to L14 cover the reporter, including that a reset which did
not take falls back to posting and that a refused post leaves the previous alarm standing, and W8 covers the
workflow naming an owner.

**A green nightly posts nothing, and that is safe only because of the liveness switch.** Do not "fix" the
missing green message. Six of seven messages used to say `Nightly green`, which is what teaches people to
stop reading a channel. Silence would be ambiguous on its own, because "green" and "the workflow stopped
firing" look identical, so the scheduled run on the default branch arms a Slack scheduled message about 26
hours out and cancels the one the previous scheduled run armed. If that nightly stops for any reason, nobody
cancels it and Slack posts the alarm on its own clock.

**Only that run owns the alarm, and that restriction is load-bearing.** A manual dispatch or a probe branch
reports as normal and leaves the alarm alone; a non-owner going quiet is the design rather than a broken path.
Letting any run reset it would measure "somebody ran the nightly at some point", which a dead schedule could
satisfy indefinitely through the occasional dispatch, and that is the exact failure the switch exists to catch.
The marker is also scoped per platform, so another platform's report in the same channel cannot cancel
this one's alarm. The clock has to live outside GitHub: a watcher hosted on the thing it watches dies with it,
which is why this is not a scheduled digest job.

The window is 26 hours rather than 25 for one reason only: scheduled runs here fire 42 to 53 minutes after
the cron, which is GitHub's documented load delay, so 24 plus 2 leaves headroom without hiding a genuinely
missed night. Widen it only against a measurement.

What the switch is *for* is a separate question, and two documented behaviours answer it rather than setting
the window. This repository is public, so "scheduled workflows are automatically disabled when no repository
activity has occurred in 60 days" applies, and GitHub announces nothing when it happens. And queued
scheduled jobs can be dropped outright under load. Neither produces an error for anything to report, which
is why the absence has to be watched from outside.

The reset runs through the same Slack API as the report, deliberately. If Slack is unreachable the reset
fails too, the switch stays armed and it fires, which is correct: the switch asserts that the channel heard
from the nightly, and if nothing could reach the channel then it did not.

Configuration, all optional, and every one of them absent means warn and skip rather than fail:
`SLACK_BOT_TOKEN` (secret, needs `chat:write`), `SLACK_CHANNEL_ID` (variable, not a secret), and
`SLACK_MENTION_CULPRITS` (variable). The last turns the probable-culprit author into an `@`-mention and
additionally needs `users:read.email`; it is off by default because the culprit is a labelled heuristic
that has been wrong before, and pinging its author at 3am is a team-norm decision. **Enabling it also widens
the blast radius of a tampered facts artifact**, which is written in the job that runs the third-party
emulator action: the author email is looked up as given, so a compromised action could make the bot ping
anyone. Off, nothing is looked up and no mention is emitted. Weigh that alongside the norm, not after it.

**The per-file culprit only names a commit that landed since the last green nightly.** `git log -1 -- <file>`
answers who touched a file last, which for an untouched file is a commit that has already passed every
nightly since, so the report used to blame week-old work for a test that had merely turned flaky. Where the
suspect range says the files have not changed, the thread reply says so and names nobody, and no author is
looked up. Where the range is unknown or its commit list came back truncated, it falls back to naming the
commit: a partial range cannot show that anything is outside it.

**A comparison that came out empty is not a comparison that could not be made**, and the two answers are
carried separately for that reason. A re-run of the very commit that went green, and a run of a commit older
than the green baseline, both prove that every culprit was already in the tree when the suite last passed, so
both clear everyone; the summary still renders no range for them, because a span from a commit to itself over
a count of zero says nothing. Rewritten history is the unknown case and falls back. Conflating the two is
what the first version of this did, and it put the blame back on precisely the runs that are flakes by
definition.

**Leave token rotation disabled on the Slack app.** The poster sends a static bearer token and implements no
refresh, so enabling rotation would make the stored secret expire on Slack's schedule and the nightly would
start warning and skipping. Nothing would go red, which is what makes it worth writing down: the failure is
a channel that quietly stops reporting. Enabling rotation means teaching the poster to refresh first.
