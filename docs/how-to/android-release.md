# Building an Android release for Google Play, and outside it

**Status:** the build path works end to end — all ten apps build, sign and pass every check. Control
is on Play's internal track (v3, uploaded by `--upload` on 2026-10-22); the other nine had their
first upload in the Console on 2026-10-22 (see *Uploading*), so later uploads can use `--upload`
once each app is in the service account's grant. The path for **outside Play** (APKs downloaded
from tenshu.app, *Releasing outside Play*) is built and dry-run with a throwaway key. The side-channel key exists and is pinned (2026-11-06);
nothing ships from it until that pin has reached Play users in a Play release (*The side-channel key*,
step 4).

The Play developer account is an **organisation** account, not a personal one, so Google's
closed-test requirement for new personal accounts (12 testers for 14 days before production
access) does not apply.

```bash
scripts/android-release.sh --init-key                 # once — generates the key into the Keychain
scripts/android-release.sh --version-code 2 control   # one app
scripts/android-release.sh --version-code 2           # all ten
scripts/android-release.sh --version-code 4 --upload internal control   # build, check, upload
```

Bundles land in `build/play/<app>-<versionCode>.aab`, and only if they passed the two checks the
script runs on every one. The Console work — permission declarations, Data safety — is
[`play-store-declarations.md`](play-store-declarations.md).

## What the script guarantees, and why it has to

Gradle reports success for both of these, and Play refuses both:

- ⚠⚠ **A bundle signed with the debug key.** The build falls back to the debug keystore whenever no
  release key is configured, so that `assembleRelease` always produces an installable APK. The
  script compares each bundle's signing certificate with the key it was asked to use.
- ⚠⚠ **A native library that is not 16 KB page-aligned.** Required for any app targeting Android 15
  or later. Ours all arrive inside dependency AARs (ONNX Runtime, MediaPipe, SQLite), so a
  version bump can reintroduce one with no change to our code. The floors are recorded beside the
  pins in `gradle/libs.versions.toml`; `scripts/lib/check_16kb_alignment.py` is the check.

## Where the key lives

In the macOS Keychain, in the same convention as `deploy/scaleway-dev/tf.sh` (account `tenshu`):

| Item | Holds |
|---|---|
| `android-upload-keystore` | the PKCS12 keystore, base64 |
| `android-upload-keystore-password` | its password |

The script writes the keystore to a temporary directory for the one Gradle run and removes it on
exit. It runs Gradle with the configuration cache off, because a cache entry would keep the
passwords under `.gradle/`.

⚠ An exported `TENSHU_RELEASE_STORE_FILE` (with `_STORE_PASSWORD`, `_KEY_ALIAS`, `_KEY_PASSWORD`)
wins over the Keychain. That is the route for CI, and for signing with a key that is deliberately
kept out of the Keychain.

⚠ The Keychain holds the only copy of a key made with `--init-key`. Export it somewhere else before
the first upload: `security find-generic-password -a tenshu -s android-upload-keystore -w | base64 -d`.

## Which key signs what

Play re-signs every app it delivers (Play App Signing is mandatory for new apps), so two keys exist:

- the **upload key** proves a bundle came from us. Google can reset it on request, which makes it an
  operational credential in the sense of [`ops-secret-custody.md`](../proposals/ops-secret-custody.md)
  D1 — the Keychain is the right home.
- the **app signing key** is the identity users' devices see. ⚠⚠ It is chosen **once per app, at
  that app's first upload**, and cannot be changed afterwards.

**Decided (2026-10-22): Google generates a separate app signing key for each of the ten apps.**
Only Google holds them. Every other channel (a download from our site; a later F-Droid channel, if F-Droid does not sign it) is
signed with a separate **side-channel key** of our own, the same for all ten.

This revises the 2026-10-18 decision, which had the other nine reuse Control's key through the
Console's "use the same key as another app in this developer account" option. All nine first
uploads (2026-10-22) got their own Google-generated key instead (table below), and on review a
shared key buys nothing here. The Console names three reasons to reuse a key: apps running in one
process, apps sharing code or data, and apps preinstalled with a given key. None applies: the apps
share no process and no files, and they reach Control over Binder, which does not compare signers.
Separate keys also keep one key's compromise to one app. The price is that
`protectionLevel="signature"` cannot gate Control's interface; the pinned digest list below can,
with ten entries per channel instead of one.

| App | Play signing key, SHA-256 (`deployment_cert`) |
|---|---|
| Control | `01:25:4D:FB:5D:67:A3:DF:F9:53:A2:6A:44:34:E7:DD:00:CB:18:C6:A8:EF:8F:93:EC:2B:BC:07:5A:CD:8D:2C` |
| Drive | `3D:9E:B2:4D:B3:51:25:A3:73:08:60:63:4A:75:4A:CA:83:AE:F0:3D:D2:76:89:EB:80:40:A0:D9:13:70:F1:39` |
| Maps | `4C:BF:59:E7:CF:DD:57:D7:2F:F5:E6:9E:9D:56:06:A9:68:01:5B:F8:29:E0:4F:EC:4C:93:7E:09:48:8A:DB:F6` |
| Timeline | `53:FE:A2:06:11:DE:19:6E:92:49:82:21:17:AD:65:8D:BA:A9:D0:18:73:52:B5:60:4C:91:9B:AD:17:22:30:97` |
| Calendar | `11:39:11:51:33:05:3C:C2:49:1E:C2:3F:F3:7B:CD:FB:1C:71:E8:F5:EE:9A:BB:74:71:1B:B8:55:9F:DA:70:76` |
| Contacts | `4C:59:1A:EF:1E:8E:42:D6:8D:67:CF:97:A7:A5:63:2A:68:1A:11:B9:C8:4E:55:D8:9A:54:5A:E4:65:87:7D:4B` |
| Fit | `93:7A:E9:AE:D3:A1:77:16:62:12:91:2B:A7:7D:6F:2C:12:31:2A:10:E0:26:66:0C:27:5E:94:2D:89:FD:71:28` |
| Photos | `43:42:15:C7:A9:7F:0C:80:C7:56:24:BA:32:7B:9B:37:46:83:D2:47:EF:BC:0B:8F:36:14:68:70:AD:73:F0:05` |
| Mia | `35:E6:05:C3:3A:5C:26:D3:7A:6B:67:5B:5A:8B:70:AA:49:68:96:E3:82:27:92:E8:C5:06:F4:B4:77:C4:15:CE` |
| Home | `52:EB:57:37:A2:25:7B:69:44:79:B0:EB:C0:F8:3E:CB:42:91:73:DF:3F:08:66:C0:F4:A9:64:BD:3B:2D:0F:65` |

Read from the Play API (`generatedApks/<versionCode>`, field `certificateSha256Hash`) — the API
route needs no Console download, and Control's value matches its `deployment_cert.der`. Re-read for
all ten on 2026-10-29 (versionCode 5): unchanged.

⚠⚠ **This table is pinned in code**, in `FirstPartySigning.PLAY_SIGNING_CERT_SHA256`
(`platform/core-common/src/androidMain`), and `FirstPartySigningTest` fails when the two differ. A new app
needs its row in both on the day of its first upload, or Control refuses it (next section).

⚠ **Mail is listed on Play but not pinned.** Its listing (`app.tenshu.mail.android`, created
2026-12-14) only reserves the package name: one draft bundle on internal testing, never sent for
review, so Play delivers it to nobody. Mail stays in `FirstPartySigning.UNLISTED_PACKAGES` until a
Mail release is sent for review; on that day its Play key (`deployment_cert`, SHA-256
`62:3C:04:29:BF:E2:37:BD:3C:E2:8E:E7:74:78:45:6D:3C:3F:A2:35:43:D6:0B:B5:FB:E9:B6:E2:28:A4:B5:CC`)
moves into the table above and into the code, in the same change. Build it with
`scripts/android-release.sh --version-code N mail`: Mail is built only when named, never by default.

⚠ **App Links read the same keys from the web.** An app that declares an `android:autoVerify` link
on tenshu.app (Drive's invite link, `/i`) is verified against
`web/apex/public/.well-known/assetlinks.json`, served at `https://tenshu.app/.well-known/assetlinks.json`.
That file lists each such app with its Play key and, once pinned, the side-channel key;
`AssetLinksTest` fails when it differs from the pins or from the manifests. A key change therefore
also needs an apex redeploy, or Play reports "Deep links not working" and the links open the browser.

⚠⚠ **There is no "sign it ourselves" route on Play.** New apps must be uploaded as App Bundles, and a
bundle requires Play App Signing, so whatever Play delivers is signed by a key Google holds. The only
choice is whether Google generates that key or we upload one.

Why not upload our own key, so that one identity covers every channel:

- **Damage stays in its channel.** A leaked side-channel key reaches only off-Play users; Play's
  one-time key upgrade would not rescue Play users from a shared one (it covers new installs on
  Android 13+ only).
- **Google's reach stays in its channel.** With a shared key Google could sign builds our off-Play
  users accept. Separate, it can sign only for Play users, which it can effectively do already.
- **Custody does not get lighter.** The side-channel key must be guarded either way once anything
  ships off Play; sharing it only widens who depends on it.
- **Accepted price:** switching one app between channels means uninstall and resync (rare, and fast
  since sync), and we can never take the Play key out, so leaving Play later means users reinstall.

⚠ The side-channel key is **not** the upload key, though both are ours. The upload key is
deliberately disposable (Google resets it); the side-channel key is a permanent identity users'
devices pin. `--init-key` makes the upload key; `--init-key --direct` makes the side-channel key
(*The side-channel key*, below).

**Side-channel key, SHA-256 (all ten apps):** `C4:D4:81:6E:D4:65:6D:59:3A:6B:FA:A6:ED:35:04:AE:C3:4B:95:C8:26:16:0B:CF:2B:C2:A5:77:3B:9D:AC:F3`

⚠ There is no dual signing to reach for. APK signature scheme v3 carries one signer plus its
rotation history, not two alternative identities, and Play delivers with exactly one key.

What this gives, and what it does not:

| | |
|---|---|
| Apps from the **same** channel | on Play, ten different signers: `protectionLevel="signature"` does not work between them, `knownSigner` with all ten digests does (Android 12+) |
| Apps from **different** channels on one device | different signers, admitted by the side-channel digest pinned beside the Play keys in `FirstPartySigning` (any API level; key rotation is followed from API 28). ⚠ Refused until that digest is pinned |
| Switching one app's channel | uninstall first — and with backups off that is a fresh store and a new pairing for that app |
| Custody | the upload key (resettable) plus the side-channel key, which only off-Play users depend on ([`ops-secret-custody.md`](../proposals/ops-secret-custody.md) D1/D5) |

⚠ F-Droid's *main* repository signs with F-Droid's own key unless the build is reproducible, so it
is a further identity under either choice. Only our own repo, or a reproducible build, carries ours.

**Built (2026-10-29): Control admits only first-party callers, and the apps check Control** (threat
model T-C-20). A Binder caller is served only if its package is one of the ten above **and** it is
signed by that app's pinned Play key, by the pinned side-channel key, or by Control's own key. The
last rule is what lets debug builds (all signed by the local debug key) and two copies from the side
channel through, with no build-type branch. Every app applies the same rule to Control before binding
it. No
`protectionLevel` is involved: `signature` cannot span ten keys, and `knownSigner` needs API 31.
⚠ The check is `hasSigningCertificate` (through `PackageInfoCompat.hasSignatures`), not a comparison of
signature bytes: it follows a key's rotation history, so a Play key upgrade does not lock out existing
installs. ⚠ Play's *internal app sharing* links re-sign with a different Google key, so builds
installed that way are refused; the internal / closed / open testing tracks use the real signing key.
⚠ Mixing channels (Control from Play, an app from the side channel, or the reverse) is refused until
the side-channel key's digest is pinned **in the build on the device**. It is pinned in the source
(`SIDE_CHANNEL_SIGNING_CERT_SHA256`, 2026-11-06), so a Play copy admits website copies only from the
first Play release that carries it.

⚠⚠ **Play holds three signing keys per app, not one** (seen on Control, 2026-10-21; the Console's
App integrity page offers them as `certificates.zip`). All three are subject `CN=Android, O=Google
Inc.`, generated at the first upload:

| File | Algorithm | SHA-256 (Control) |
|---|---|---|
| `deployment_cert.der` | RSA 4096 | `01:25:4D:FB:…:5A:CD:8D:2C` |
| `hybrid_classical_cert.der` | RSA 4096 | `21:8C:69:0C:…:8E:B9:B0:44` |
| `hybrid_pqc_cert.der` | ML-DSA-65 (post-quantum) | `38:1F:D1:22:…:FB:E7:4E:02` |

This is Play's post-quantum hybrid signing from the Android 17 cycle (a classical plus an ML-DSA
signature over the APK). **Android 16 (checked 2026-10-22, Control from the internal track on a
OnePlus):** the installed APK has one signer, `deployment_cert` (`01:25:4D:FB:…`), APK Signature
Scheme v3, no rotation lineage; beside it sits Play's *source stamp* (`32:57:D5:99:…`), which marks
the install as coming from Play and is not an app identity.
**Android 17 (checked 2026-10-29, Control versionCode 5's Play-generated APK on an API 37 emulator):**
the APK carries a signing block apksigner 36 does not know (id `0x70e1c89f`, ~24 KB) holding all
three certificates. The platform reports the **ML-DSA** certificate (`38:1F:D1:22:…`) as the current
signer, and `deployment_cert` and `hybrid_classical_cert` as past signers in a rotation lineage
(`dumpsys package` → `past signatures`). `hasSigningCertificate(deployment_cert)` therefore still
matches, and a debug Drive built with the pin bound that Control. So pinning `deployment_cert` alone
is right. ⚠⚠ Anything that compares the *current* signer, or apksigner 36's single-signer view,
gets Android 17 wrong. ⚠ Play also says it will prompt for a signing key upgrade
at least every two years, so the Play key is **not** fixed for an app's lifetime: the pinned list
must expect rotation, which is one more reason to use `hasSigningCertificate`.

Optional, also not built: Play's **code transparency** lets us sign a hash list of the bundle's code
with a key of our own; the delivered APKs carry it, so anyone can verify Google shipped exactly our
code. It does not change the signer and can be added at any later release.

## Versions

`versionCode` and `versionName` are set for all ten apps in the root `build.gradle.kts`, from
`-Ptenshu.versionCode` / `-Ptenshu.versionName`. The script requires `--version-code` because Play
refuses a code it has already seen for an app, and a default would be right exactly once.
⚠ The codes are **per app** on Play and are not all equal: 1.0.2 (2026-11-06) is code 9 for nine
apps and **10 for Fit**, whose 1.0.1 already used 9. Take the next code above the highest any app
has (`play_publish.py check`), so all ten line up again. ⚠ Read it from Play, never from this
page: on 2026-12-07 production was 1.0.5 (code 14) for eight apps while this line still said 11,
and an F-Droid build was first signed as 1.0.3 because of it.

⚠ Once a release is live in every channel (Play, the direct APKs, macOS, Linux), set
`store/released-apps.json` to its version and the commit it was built from: the website's build is
checked against it ([`deploy-apex.md`](deploy-apex.md)). Late is safe, early is not.

## Uploading

`--upload <track>` sends every bundle that passed to that Play track (`internal`, `alpha` = closed
testing, `beta` = open testing, `production`) as the track's **only** release, rolled out to
everyone on it. `scripts/lib/play_publish.py` does the API work and can be run on its own: `check
<package>` proves the credentials and app grant and prints each track without changing anything;
`upload --track T <package> <aab>` uploads a bundle that is already built, and
`promote --from internal --to production --version-code N <package>` moves a tested release to
another track without re-uploading (Play refuses a version code twice). It refuses unless the
source track's one completed release is exactly `N`, so a newer upload since the test is never
promoted by accident. Before building, the
script runs `check` for every requested app, so a missing grant fails in seconds, not after the
build.

The credential is a Google Cloud **service account** (project `tenshu`, no organization —
`play-upload@tenshu.iam.gserviceaccount.com`) with the *Google Play Android Developer API* enabled
and no Cloud roles at all. Its JSON key sits in the Keychain item `play-service-account` (account
`tenshu`); `TENSHU_PLAY_SERVICE_ACCOUNT_FILE` overrides it. Its Play rights are granted per app in
the Console under *Users and permissions*, so **each new app must be added to its grant** before
`--upload` reaches it.

⚠⚠ **An app's first upload cannot go through the API.** The app has to exist in the Console, and
its app signing choice — "Let Google generate" for every app (above) — is made only in
the Console's first-release flow. Upload the first bundle there by hand; every later one can use
`--upload`.

⚠ While an app has other changes in review, Play refuses the commit with HTTP 400 *"Changes cannot be
sent for review automatically"* — even after those changes were sent for review (Fit, 2026-11-11).
`play_publish.py upload --changes-not-sent-for-review …` commits the release anyway; it then waits in
the Console until you send it for review there. `android-release.sh --upload` does not pass it, so a
refused app stops the run: upload that app and the ones after it by hand.

⚠ An app Play still treats as a draft (never released on any track) accepts only `status: draft`;
`play_publish.py upload --status draft` is for that case. Not fastlane `supply` (which the iOS listings
use, `store-listings.md`): uploading is four API calls, and the Android release path then needs no
Ruby toolchain. Listings and screenshots for Play may still go through `supply` later.

## R8 and native code

Every app's release build runs R8 — shrink and optimize, **never rename** (`-dontobfuscate`; the
source is public). Configured once in the root `build.gradle.kts`, rules in
`gradle/android-release-rules.pro`. Control's code went from 84.9 MB to 9.7 MB.

⚠⚠ **R8 cannot see native code reaching Java by name.** ONNX Runtime and MediaPipe ship no R8 rules,
so R8 emptied the classes their `.so` files construct, Gradle reported success, and Control aborted
on *Index now* (2026-10-22, `NoSuchMethodError: ai.onnxruntime.NodeInfo.<init>`). The debug build
is not minified, so neither the smoke gate nor an emulator launch reaches it.
`scripts/lib/check_jni_classes.py` now refuses such a bundle: it reads every class name out of the
`.so` files and looks it up in the dex. A new or bumped native dependency that trips it needs a
`-keep` in the rules file.

⚠⚠ **R8 cannot see code that counts stack frames either.** MediaPipe logs through Flogger, whose
`StackBasedCallerFinder` names a logger by skipping a fixed number of frames. R8 inlined it into
`FluentLogger.forEnclosingClass`, the count landed on the wrong frame, and MediaPipe's `Graph`
failed its static initialiser — face detection never ran in Control 1.0.2 from Play (2026-11-11,
`IllegalStateException: no caller found on the stack for: …FluentLogger`), while search, which is
ONNX only, worked. `-keep class com.google.common.flogger.**` fixed it. Two guards:

- `scripts/lib/check_stack_frames.py` (run by `android-release.sh` on every bundle and APK) refuses a
  dex in which a listed frame-counting method no longer exists as a method. It is structural: it
  catches only the methods in its table, so a new stack-walking library needs an entry.
- `ReleaseStackWalkerInstrumentedTest` runs MediaPipe inside the R8-processed Control on an emulator:

  ```bash
  ANDROID_SERIAL=emulator-5600 ./gradlew :control:connectedReleaseAndroidTest \
    -Ptenshu.control.testBuildType=release \
    -Pandroid.testInstrumentationRunnerArguments.class=app.tenshu.control.android.release.ReleaseStackWalkerInstrumentedTest
  ```

  ⚠ That is the Play rail. For the build that ships outside Play add
  `-Ptenshu.android.billingRail=stripe`, which needs a release key configured
  (`TENSHU_RELEASE_STORE_FILE` and its three companions; a throwaway key will do for a test).

  Its detector half runs only when `face_landmarker.task` and `scripts/inference/face-probe-photo.jpg`
  are pushed to `/sdcard/Android/data/app.tenshu.control.android/files/`; otherwise it prints why it
  skipped. Under that property `apps/control/control/release-test-rules.pro` joins Control's release R8 run (the
  test APK uses the app's copy of `kotlin` and `androidx.tracing`, so those must survive); a shipped
  release never carries it (`android-release.sh` refuses to run with the property set). ⚠ So the
  test's R8 output keeps `kotlin.**` where the shipped one does not: fine for Flogger, but it can hide
  a missing Kotlin keep. ⚠ Not in any gate: nothing runs it unless a release does.

**Native debug symbols** go into the bundle for Play's crash reports
(`debugSymbolLevel = "SYMBOL_TABLE"`). That needs the NDK pinned as `ndkVersion` in the root
`build.gradle.kts`; without it AGP skips the step silently, so the release script refuses a bundle
without symbols. ⚠ Only the bundled SQLite and ONNX Runtime's JNI glue carry symbols — the
vendors strip ONNX Runtime itself and MediaPipe, so their native frames stay unnamed.
Installing the NDK by hand (this SDK has no `sdkmanager`): download
`android-ndk-r28c-darwin.zip` from `dl.google.com/android/repository/`, check its SHA-1 against
`repository2-3.xml`, unpack it to `$ANDROID_HOME/ndk/28.2.13676358`.

## Releasing outside Play

For phones without Google Play: an APK per app, downloaded from `tenshu.app/apps/<app>/download/android`.

```bash
scripts/android-release.sh --init-key --direct                 # once, by the maintainer (below)
scripts/android-release.sh --direct --version-code 6           # all ten
scripts/android-release.sh --direct --version-code 6 drive     # one app
```

Output, written only if every APK passed: `build/direct/<app>-<versionCode>.apk`, `SHA256SUMS`
(`shasum -a 256 -c SHA256SUMS` verifies it), `release.json` (version, each file's SHA-256 and size,
the signing certificate) and `signing-cert-sha256.txt`. Publish the certificate digest on the download
page next to the checksums: it is what a user can compare against `apksigner verify --print-certs`.

What `--direct` changes, and why:

- ⚠⚠ **`assembleRelease` with `-Ptenshu.android.billingRail=stripe`.** A Play build must never offer
  Stripe and a build for outside Play must sell without Play Billing
  ([`commerce-store-link-out.md`](../proposals/commerce-store-link-out.md) D3). The script checks the
  generated `BillingRailConfig` says `STRIPE`.
- ⚠⚠ **Signed by the side-channel key, and refused unless that key is the one pinned in
  `FirstPartySigning`.** An APK signed by an unpinned key cannot talk to a Play-installed app in
  either direction, and once published it cannot be withdrawn from users' phones.
  `--allow-unpinned` is for a dry run before the key exists: it writes to `build/direct-unpinned/`,
  which must never be published.
- ⚠⚠ **No debug-key fallback, at the Gradle level too.** With the Stripe rail and no release key
  configured, the root `build.gradle.kts` fails `packageRelease` / `signReleaseBundle` instead of
  signing with the debug key. Play re-signs a bundle; nothing re-signs an APK we hand out.
- ⚠⚠ **Production endpoints only.** A `local.properties` line, a `TENSHU_*` variable or a `-P` flag
  silently repoints the relay, commerce or the trusted issuer for every later build. The script runs
  the three generators in the same Gradle invocation and refuses anything but `relay.tenshu.app`,
  `commerce.service.tenshu.app` and no extra issuer (`scripts/lib/direct_release.py endpoints`).
- **The bundle checks that apply to an APK**: signer (with `apksigner`, since an APK for minSdk 24 has
  no v1 signature for `keytool` to read), 16 KB ELF alignment, R8 and JNI, no INTERNET in a client.
  Plus the APK's **zip** alignment: an uncompressed native library is mapped straight out of the APK,
  so it must start on a 16 KB boundary in the zip. Play does that for the APKs it builds; for ours,
  AGP does it today (the dry run passed), and the check catches a build that stops. And the package name and `versionCode` read back from each APK, so a
  stale APK from an earlier build is not shipped.
- No native-symbol check: symbols travel in a bundle for Play's crash reports, and an APK has no
  such consumer.

`versionCode`: use the same number as the Play release of the same code. Android refuses to update an
installed APK to a lower code, and the two channels never update each other's copies (different
signers), so one sequence for both is simplest.

Tests: `python3 scripts/test_direct_release.py` (the checks, and the script's refusals before it
builds). **Dry run, 2026-10-31:** all ten apps built and passed every check with `--allow-unpinned`
and a throwaway key (the key was discarded; nothing was published).

### Reproducible builds

Only an F-Droid channel needs them (`android-direct-apk-distribution.md` Phase 3). F-Droid's main
repository builds every release from source itself. Without a reproducible-build setup it signs the
result with its own key, which `FirstPartySigning` does not admit. With one, it publishes the APK we
signed, when its own build is the same file.
⚠⚠ A release that does not reproduce is then **not published there at all**: F-Droid users stay on the
old version and, under House Rule 9, meet the skew fence.
⚠ The side-channel key never leaves the maintainer's machine for this. F-Droid needs the signed APK
at a public URL and the certificate digest; it copies the signature, it does not sign.

Two settings in the root `build.gradle.kts` exist for this, on every release build:

- `dependenciesInfo { includeInApk = false }`. AGP's dependency-metadata block sits in the APK signing
  block, encrypted for Google, and differs on every build. A Play bundle keeps its copy.
- `vcsInfo.include = false`. `META-INF/version-control-info.textproto` carries the git commit hash, or
  `NO_VALID_GIT_FOUND` when AGP cannot read the checkout, which is every git worktree. Two clones of
  one commit agree on it; a worktree does not, and neither does a build from this repository against
  one from the public repository, whose commit hashes are its own. Off for bundles as well.

**Measured, 2026-11-30, build cache off, Home:** with both settings off, two clean builds of
`:home-android` in the `--direct` configuration, from clones at different paths on one Mac, were the
same file. Before, a build in a git worktree and one in a clone differed in exactly those two places
(the worktree wrote `NO_VALID_GIT_FOUND`); the other 114 of 115 zip entries were already identical.
All ten apps build in that configuration with neither in the APK.
⚠ Compare with `--no-build-cache`: with the local build cache on, the second build restores the first
one's task outputs, so the two agreeing proves little.

⚠⚠ **Control and Photos do not reproduce, and the cause is R8 9.5.** Two clean builds of `:control`
at one commit, in checkouts at different paths, differed in 3 of 450 zip entries (`classes.dex`,
`classes2.dex`, `assets/dexopt/baseline.prof`). Every native library, resource and other asset was
identical, so ONNX Runtime and MediaPipe are not the problem. The checkout is not the cause either:
the R8 step alone, repeated in **one** checkout on the same inputs, gives one of two outputs.

| App, R8 9.5.28 (bundled with AGP 9.5.0) | R8 runs | Outputs |
|---|---|---|
| Control | 6 | two, 3 and 3 |
| Photos | 20 | two, 17 and 3 |
| the other eight | 6 each | one |

- **Control:** one method differs, `ExecutionContext.invalid` (`MailRows.kt`, `:mail-service-proxy`).
  R8 keeps Kotlin's null check on the receiver in one output and removes it in the other.
- **Photos:** one method differs, an internal `emitAbort` of kotlinx.coroutines. R8 narrows its last
  parameter to `ContinuationImpl` in one output and leaves it `Continuation` in the other.
- Both are what R8 concludes about a method parameter, and that conclusion is not stable. The rest of
  the difference follows: R8 writes a hash of its mapping into every class (`r8-map-id-…`), so a dex
  with no code change differs too, and the baseline profile is derived from the dex.
- ⚠ Neither method is special to its app, so assume any app can meet this at another commit
  (measured at one commit only). Two builds agreeing proves little: Photos agreed 17 times in 20.

What was tried, on Control's R8 inputs unless it says otherwise:

| Tried | Result |
|---|---|
| R8 9.5.34 (`android.r8.versionOverride`) | two outputs, 9 and 7 of 16 |
| One R8 thread (`android.r8.threadPoolSize=1`; `--thread-count 1` on R8's command line) | two outputs, so it is not a race between threads |
| `-processkotlinnullchecks keep` | two outputs, 10 and 6 of 16 |
| `-assumenosideeffects` on `Intrinsics.checkNotNullParameter` | one output in 16, but it only removes the check Control flips on. Photos' case has no null check in it |
| **R8 9.6.0-alpha16** | **one output:** Control 16 of 16, Photos 24 of 24, then all ten apps 6 of 6 |

R8's own history explains the last row. Its 9.6 branch carries four fixes dated 2026-10-25 to
2026-10-29 ("Fix nondeterminism when compiling YouTube", "… AGSA", "… in TuskyApp", "… in Signal
app") that its 9.5 branch does not have, checked up to 9.5.35. Which of them fixes ours was not
established.

⚠⚠ **So nothing in this build was changed: every release built from this tree uses the plugin's own
R8.** The one rule that quietened Control would have hidden a symptom and changed what all ten apps
do on a null argument. **F-Droid alone gets the pre-release R8, on its own branch** (maintainer's
decision, 2026-12-03; see *The F-Droid branch and the Linux check* below), until the Android Gradle
plugin ships R8 9.6 as stable. ⚠ R8 9.6 is necessary, not shown to be enough: eight apps had six runs
on it, and the list under *Not measured* still stands. At that plugin bump, run
`scripts/android-r8-repeat.sh`: it repeats only the R8 step for every app, 20 times, and exits 1 when
any app gives two outputs (`--r8 <version>` measures another R8 without changing the build).
⚠ To take one case apart, `-Dcom.android.tools.r8.dumpinputtodirectory=<dir>` on a `--no-daemon`
Gradle run writes R8's exact inputs as a zip, which `java -cp r8.jar com.android.tools.r8.R8` replays
in about a minute, with `--android-resources` or most of the code is shrunk away.

**Mac against Linux, Home (2026-12-02): the same file, once the Linux side had the NDK.** The Linux
side was an x86-64 `debian:trixie` container with Debian's OpenJDK 21.0.13, run under Rosetta in a
Colima VM on the same Mac, building a fresh clone at another path. The Mac side was Temurin 21.0.7 on
arm64. Both built the same commit in the `--direct` configuration with `--no-build-cache` and the
same throwaway key.

1. The first Linux build differed from the Mac's in one of the APK's 114 entries,
   `lib/arm64-v8a/libsqliteJni.so`, which it had packaged unstripped.
2. With the NDK installed, a second Linux build from a new clone had the Mac build's SHA-256,
   signature included.

So in this one comparison the operating system, the emulated x86-64 host and the other JDK build did
not reach Home's APK. ⚠ One build per side: the section above shows how little one agreement proves.
⚠⚠ **A build machine without the pinned NDK (`ndkVersion` in the root `build.gradle.kts`, r28c
today) still builds, and its APK differs.** The container had the SDK licences and the plugin fetched
the platform and build-tools by itself, but not the NDK. The only sign is one log line, "Unable to
strip the following libraries". An F-Droid recipe will need to name that NDK, unless its build
server turns out to supply it. On Linux the archive is `android-ndk-r28c-linux.zip`, installed as
under *Native debug symbols* above.
⚠ This was a container on the maintainer's Mac, not real x86-64 hardware and not F-Droid's build
server, and Home only.

#### The F-Droid branch and the Linux check

`fdroid-release` is a branch of the **public** repository: one release commit plus one commit that
sets `android.r8.versionOverride` in `gradle.properties`. An F-Droid recipe builds from it.

```bash
# inside a clone of the public repository, on its current master (older tags lack the script)
scripts/fdroid-release-branch.sh v1.0.2     # base: the released tag. Replaces the local branch; never pushes
```

⚠⚠ **The APK F-Droid is to equal must be built from that branch's commit as well.** Another R8
writes another dex, so the `--direct` APK on tenshu.app is not that file. An F-Droid release is a
second binary, signed with the same side-channel key.
⚠ `android-release.sh --direct` has not been run in a public clone or on that branch.
The override in `gradle.properties` takes effect: Home's, Control's and Photos' dex then carry
R8's own marker for 9.6.0-alpha16. The script refuses the private repository, because a branch pushed from
there publishes its history.

The workflow **Android reproducible build** (`.github/workflows/android-reproducible.yml`) builds
one app in a `debian:trixie` container on an x86-64 runner, with the pinned NDK and a signing key it
makes and discards. Start it by hand and choose the commit under "Use workflow from"
(`fdroid-release`, or a tag): it builds the ref it is started from, so that ref must contain the
workflow file, which a tag cut before 2026-12-03 does not. ⚠⚠ It takes no input naming another ref
on purpose: a run started from the default branch shares that branch's Actions cache, which a build
of other code could then write into. Compare its artifact with the
APK built here:

```bash
scripts/android-apk-compare.py build/direct/home-9.apk ~/Downloads/home-9-linux-NOT-A-RELEASE.apk
```

Exit 0 means the two files have one SHA-256 once the APK signing block is cut out of each: every
entry, header and padding byte. (Checked with two Home builds signed by different keys.) ⚠ That is
what F-Droid needs to publish our signature, not proof that it will: F-Droid copies the signature
onto its own build and verifies the result on its own server.
⚠ When they differ, look first at what the local build compiled in: `local.properties` and the
environment feed origins and ids into `:identity-service` and `:ui-core`, and the runner has
neither. A checkout of the public repository has no `local.properties`.
**Measured with it, 2026-12-04, on the public repository's `fdroid-release` (public master plus
the R8 line), version 9 / 1.0.2, every build with its own throwaway key:**

| App | Runner builds (x86-64 Debian) | Mac build of the same commit | Result |
|---|---|---|---|
| Home | 1 | 1 | the same apart from the signature |
| Control | 3 | 1 | all four the same apart from the signature |
| Photos | 3 | 1 | all four the same apart from the signature |
| Drive, Maps, Timeline, Calendar, Contacts, Fit, Mia | 2 each | 1 each | all three the same apart from the signature, for each app |

So a build from the public export, on real x86-64 Debian, with the pre-release R8, equalled the Mac
build for all ten apps, the two that flip under the bundled R8 included. A job took 6 to 12 minutes.
⚠ One further Calendar run failed after 19 s, before compiling anything: Gradle could not fetch a
plugin (`co.touchlab.skie`) from the plugin repositories. A second start passed. A build that
fetches from the network can fail this way on F-Droid's server too.
⚠ Four agreeing builds are thin for an app that agreed 17 times in 20 on the bundled R8: three more
agreeing builds would be seen about six times in ten even with that defect still there. The 24
agreeing R8 runs for Photos above are the stronger evidence; these runs add the second machine.
⚠ Nothing in this repository runs the workflow: internal Actions are off, and it is started by hand
on the public one.

⚠⚠ **Not measured:** F-Droid's own build server; an APK signed with the side-channel key (every
comparison used throwaway keys); more than three builds of any app but Control and Photos. ⚠ A reproducible
release is cut from a checkout of the **public** repository at the
released tag: the export rewrites strings, and one that reaches the binary would differ.

#### The F-Droid recipe

F-Droid keeps one file per app in its `fdroiddata` repository, `metadata/<application id>.yml`.
`scripts/fdroid-metadata.py` writes the ten for one release; nothing here sends them anywhere.

```bash
scripts/fdroid-metadata.py --commit <full hash of the fdroid-release commit> \
    --version-code 9 --version-name 1.0.2 \
    --binaries 'https://<host>/<path>/%v/tenshu-{app}-%c.apk' --out ~/src/fdroiddata/metadata
```

| Line in the recipe | Why |
|---|---|
| `commit:` | The `fdroid-release` commit, as a full hash. F-Droid's documentation asks for that, not a branch or tag name. |
| `subdir:` + `gradle: [yes]` | F-Droid runs `assembleRelease` inside the app's module, with the `gradleprops` as `-P` flags: the Stripe rail and the version, as `--direct` passes them. |
| `sudo:` | JDK 21 for Gradle and JDK 17 for the modules' toolchain, both from Debian. F-Droid's build image is trixie, which has no JDK 17 package, so that one comes from bookworm, as in other recipes. |
| `sed … '/foojay/d'` | Removes the plugin that downloads JDKs. F-Droid's scanner refuses it (its only finding in the source tree), and with it gone a missing JDK fails the build. |
| `echo tenshu.releaseStoreFile=… >> ../../../local.properties` | F-Droid deletes `signingConfig = release` from the root `build.gradle.kts` and builds unsigned. The Stripe rail refuses to package without a configured key; this line answers that check. The file it names is never opened. |
| `ndk: r28c` | The pinned NDK. Without it one library is packaged unstripped and the APK differs. |
| `AntiFeatures:` (Control only) | `TetheredNet`, declared by us with its reason. `fdroid rewritemeta` folds a reason longer than one line, so the generator keeps it short. |
| `Binaries:` + `AllowedAPKSigningKeys:` | F-Droid downloads our signed APK, copies its signature onto its own build and publishes only if that verifies and the signer is the side-channel key. |

**Checked 2026-12-04 on the Mac, with F-Droid's own tools (fdroidserver 2.4.6, apksigcopier 1.1.1)
against the public `fdroid-release` commit:**

- `fdroid lint` with fdroiddata's category list passes for all ten, and `fdroid rewritemeta` leaves
  the files as written (fdroiddata's CI refuses a file either would change).
- F-Droid's source scanner finds one thing in the tree: the foojay plugin.
- Home and Control were built the way the recipe does: signing removed by fdroidserver's own
  function, the foojay line deleted, JDK download off and only JDK 21 and 17 offered, the
  `local.properties` line as written (Home; Control with a throwaway key file). Each gave
  `*-release-unsigned.apk`, and `apksigcopier compare` put the signed Mac APK's signature on it and
  verified. So an unsigned build equals a signed one here, and no module asked for a third JDK.
  ⚠ fdroidserver also appends `sdk.dir` and `ndk.dir` to `local.properties` and sets
  `SOURCE_DATE_EPOCH`; these two builds had neither.
- `apksigcopier compare`, the check F-Droid publishes by, also passes for all ten pairs of Mac APK
  and runner APK from the table above. The signature of another app is refused.

**Control and F-Droid's APK scanner.** MediaPipe Tasks brings Google's `datatransport` runtime and
upload backend, and with them `com.google.firebase.encoders`, which the scanner refuses by package
name (17 findings in the Control built from `fdroid-release` commit `46e5581b`). A build for
outside Play now leaves both libraries out: `apps/control/control/build.gradle.kts` (*No telemetry library*)
excludes them, and `apps/control/control/src/noTelemetry` holds the three types MediaPipe's one calling class
(`RemoteLoggingClient`) links against, which drop every event. The Play rail is unchanged: Play
Billing calls the real runtime there, and the manifest keeps its upload backend out.
Measured 2026-12-04 on a Stripe-rail release built from this tree: the scanner reports 0 problems,
the dex holds no `com/google/firebase` class and the manifest no datatransport component.
`checkNoTelemetryLibrary<Variant>` fails the build if either library resolves again; it reads
Maven coordinates, so classes shaded into another artifact would pass it. The smoke gate compiles
the stand-ins and runs that check on the Stripe rail.
`ReleaseStackWalkerInstrumentedTest.mediaPipeUsageLoggingDoesNotThrow` makes MediaPipe's logging
call; it passed on the Stripe-rail R8 build on an Android 17 emulator. ⚠ That proves little: R8
inlines the stand-ins to nothing there. What holds them to MediaPipe is their signatures, read
against `RemoteLoggingClient`'s bytecode in 0.10.35, and a debug Stripe-rail run of the test
(`:control:connectedDebugAndroidTest` with the rail property; passed the same day).
⚠ Its detector half did not run in that pass (no model pushed), so no face task has been created
on this build (`tech-debt.md`). **Re-cut 2026-12-06:** the public `fdroid-release` branch is now
`f8131df85bd27af24eb14a8f21aa642c9dd804e2`, which has this change. All ten apps built from it on
the Mac (Stripe rail, throwaway key) pass the APK scanner with 0 problems. The same day all ten were
built from it on the Debian runner (workflow *Android reproducible build*, runs 47655562052 to
47655588305): each equals the Mac build apart from the signature (`android-apk-compare.py`), and
`apksigcopier compare` passes for all ten pairs and refuses a wrong pair. **Re-cut 2026-12-07:**
the branch is now `d000df23f69a0efc315ab4d302f024d9ca45cfe0` (public master `cf1dd562` plus the R8
line and, for the first time, the 60 listing files). The same three checks were repeated on it with
the same result: 0 scanner problems for all ten Mac builds, and all ten Debian runner builds (runs
47792613313 to 47792760733) equal the Mac builds apart from the signature, with
`apksigcopier compare` passing for each pair. The unsigned builds in F-Droid's image are under *Not done* below.

⚠⚠ **Not done:**
- **No recipe was built on F-Droid's server.** What has run (2026-12-07) is the build itself: the
  workflow *F-Droid build check* (`scripts/fdroid-build-check.sh`) runs the steps of fdroiddata's
  CI job `fdroid build` in F-Droid's build image (`buildserver-trixie`, built 2026-12-01;
  fdroidserver `e9dcaa11`). Nine recipes (all but Maps) built from `d000df23` there: runs
  47821175901 (Home), 47821195956 (Control), 47823481747 to 47823550615 and 47826016269 (Mia).
  For each, `apksigcopier compare` put the Mac APK's signature on the unsigned result and it
  verified. Along the way fdroidserver fetched NDK r28c by itself, its source scan passed, and
  Debian's JDK 17.0.19 gave the same bytes as Temurin 17.0.18.
  ⚠ The first attempt failed at `sudo:` (no JDK 17 in trixie), which is why the recipe names
  bookworm. ⚠ Mia's first run failed after 16 s resolving a Gradle plugin the other eight had
  resolved from the same file; the second run passed. A download failure can do the same on
  F-Droid's server. ⚠ The workflow leaves out that job's `fdroid publish` and
  `tools/audit-gradle.py`.
- **Published, not submitted.** 1.0.6 (code 15) of the nine apps (not Maps) is the GitHub release
  `fdroid-1.0.6` of the public repository, tagged on `fdroid-release` (`d000df23`):
  `android-release.sh --direct --version-code 15 --version-name 1.0.6` run by the maintainer in a
  clone of the public repository, after a throwaway-key run of the same script
  (`--allow-unpinned`). All nine carry the pinned certificate and pass F-Droid's APK scanner, and
  `apksigcopier compare` verifies each against the unsigned build from F-Droid's image (runs
  47848144611 to 47848737556); a wrong pair is refused. The recipes' `Binaries:` is
  `https://github.com/B3nedikt/Tenshu/releases/download/fdroid-%v/{app}-%c.apk`. With that line
  kept, Home and Control were built once more in F-Droid's image (runs 47851562429, 47851620459):
  fdroidserver downloaded the file, logged *compared built binary to supplied reference binary
  successfully* and accepted the signer. The other seven were not run with the line.
  ⚠ The version follows Play, which was at 1.0.5 (code 14); a first set signed as 1.0.3 (code 11)
  was discarded unpublished. ⚠⚠ **F-Droid closed all nine merge requests on 2026-12-08**
  (`fdroid/fdroiddata!61094` Control, `!61096` to `!61103` the other eight; opened 2026-12-07,
  one per app as the template requires, every pipeline green including the download-and-compare
  against the release assets). The reviewer's reasons, and what was answered on `!61094`:
  - **Inclusion policy, Quality point 6:** three months of active development in public. The
    public repository was created 2026-11-06, so the earliest date is 2027-02-06. ⚠ Read this
    point against the repository's age before any submission; it was ticked unread here.
  - **Listing images belong in the source repository**, not in fdroiddata. Decided: screenshots
    on the `fdroid-release` branch only, in the Triple-T layout next to the texts. Not built.
  - **Build on JDK 21 only.** The shared modules ask for a JDK 17 toolchain, so the recipe
    installs one in `sudo:`. Not changed.
  - **One repository for many apps.** Answered: it stays one repository; per-app release tags
    come with separate releases (`core-schema-fence-relaxation.md`), planned for February.
  - **Automatic updates** were promised too: the update checker copies a build entry without
    rewriting `gradleprops`, where the version is, so the version has to be read from a file
    at the tag (`UpdateCheckMode: Tags`). Not done.
  Resubmit Control alone first, the other eight once it is merged. The JDK change and the
  version file each need a new signed release, since the APKs must match F-Droid's build.
  The generator writes `AuthorName` and `AuthorEmail`, which the template asks for.
- **Listing images in fdroiddata, and Maps' screenshots.** See *The F-Droid listing*.
- **Anti-features: one declared, two left to the reviewers.** Control's recipe declares
  `TetheredNet`: Android has no setting for the relay address, which is fixed at build time. Not
  `NonFreeNet`, because the relay and the commerce server are in the public repository under
  Apache-2.0. The other apps declare nothing; they hold no `INTERNET` permission. For the merge
  request text, undeclared: storage is sold through Stripe (optional), and Control downloads
  models from tenshu.app on request, whose licences were not checked against F-Droid's rules.
  The label can go once Control on Android has a relay address setting (`control-ia.md`).
- ⚠ Play Billing is on no Stripe-rail classpath, but its coordinate is in
  `gradle/libs.versions.toml`. The scanner did not flag it; a reviewer may ask.

Tests: `python3 scripts/test_fdroid_metadata.py` (the constants against the build and this file,
the refusals). ⚠ They do not run F-Droid's tools. Those are a `pip install fdroidserver` away:
`fdroid lint` and `fdroid rewritemeta` inside a directory holding `metadata/` and fdroiddata's
`config/categories.yml`.

#### The F-Droid listing

F-Droid has no listing form. It reads name, summary and description from the app's source at the
commit it builds, or from fdroiddata's own `metadata/<application id>/<locale>/` (and, failing
both, the recipe's own fields and the APK's label). A separate repository or a bucket is not read.

```bash
scripts/fdroid-release-branch.sh <release>   # in the public clone: writes and commits the texts
scripts/play-listing-assets.py control drive maps timeline calendar contacts fit photos home mia
scripts/fdroid-listing.py images --from build/store/play --out ~/src/fdroiddata/metadata
```

**Texts are on the `fdroid-release` branch only**, per app, at
`<module>/src/main/play/listings/<locale>/` (`title.txt`, `short-description.txt`,
`full-description.txt`; `en-US` and `de-DE`). F-Droid reads them at the commit it builds, which is
always that branch's, so `fdroid-release-branch.sh` runs `scripts/fdroid-listing.py write` at the
cut and commits the 60 files next to the R8 line. Master ignores those folders (`.gitignore`), so
no file has to be kept in step with the Play copy. ⚠ A copy the generator refuses would stop the cut
of a tag that can no longer be fixed, so the pre-commit hook runs `fdroid-listing.py validate` on
every commit touching `store/`. ⚠⚠ Not
`fastlane/metadata/android/`: fdroidserver reads that at the repository root only, so ten apps
would share one listing. The per-module place it does read is the layout of the Triple-T publishing
plugin (`copy_triple_t_store_metadata`, found through the recipe's `subdir`); we do not use that
plugin, only its folder names. The files are generated from the Play copy (`store/<app>/play/`,
`docs/how-to/store-listings.md` §8) with one sentence changed, the one that says where to get
Tenshu Control, so the Play checks and `claims.md` cover them. Edit the Play copy, never these.
⚠ A text change reaches F-Droid with the next `fdroid-release` cut, not before. ⚠ A base older
than `scripts/fdroid-listing.py` gets no listing; the cut says so.

**Images are not in this repository.** The captures live in R2 and the icons are generated, and
the assembled set for all ten apps is 33 MB. `images` copies icon, feature graphic and phone
screenshots into an fdroiddata clone, in the layout F-Droid reads there; they go in with the merge
request.

**Checked 2026-12-06 with fdroidserver 2.4.6's own functions** (`copy_triple_t_store_metadata`,
`insert_localized_app_metadata`, `ingest_screenshots_from_repo_dir`) over this tree and the ten
recipes: name, summary and description are read for all ten apps in both locales, and icon,
feature graphic and screenshots are indexed from the `images` output. The cut itself was run in a
throwaway repository made from this tree: one commit, `gradle.properties` plus the 60 files.
The first real cut with the files is `d000df23` (2026-12-07): the ten APKs built from it have the
same entry counts as those from the cut before it, which had no listing files, so nothing
packages `src/main/play`.

⚠⚠ **Not done:**
- **No screenshots and no feature graphic for Maps.** Its captures are a local folder that was
  never published (`store/maps/play/listing.json`), so a fresh clone assembles nothing for it.
  Calendar, Contacts and Fit were in the same state until 2026-12-07 and now name their published
  captures: five screenshots and a feature graphic in each locale, assembled and run through
  `fdroid-listing.py images` that day.
- **No feature graphic for Photos.** Its screenshots are framed renders, and the graphic is drawn
  from unframed captures only.
- Nothing was sent to fdroiddata, and F-Droid's reviewers may prefer images in the source
  repository.
- ⚠ The copy says what the Play build does. That every sentence holds for the build without Play
  Billing was not re-read app by app; the only sentence changed is the store one.

Tests: `python3 scripts/test_fdroid_listing.py` (also in web CI). ⚠ They do not run F-Droid's
tools. ⚠ fdroidserver's
master was read for the same folder rule on 2026-12-06, not run.

### Publishing a direct release

`build/direct/` goes to the release bucket (`releases.tenshu.app`, its own R2 bucket and key:
[`deploy/cloudflare-releases/`](../../deploy/cloudflare-releases/README.md), decision D3), and the
committed `store/android-release.json` records it. The download pages are rendered from that file at
build time (the proposal's Phase 1 item 5).

```bash
scripts/android-direct-publish.sh --dry-run    # the checks and the manifest diff; no network, no writes
scripts/android-direct-publish.sh              # upload what is missing, then rewrite the manifest
scripts/android-direct-publish.sh --verify     # download every APK the manifest names and check it
```

Prerequisites, once: the bucket applied (`deploy/cloudflare-releases/tf.sh apply`, the maintainer's
call) and its own publish key in the Keychain (`r2-releases-access-key-id` / `-secret-access-key`;
the module README says how). Commit `store/android-release.json` after the run.

It refuses, before any network call:

- ⚠⚠ **`build/direct-unpinned/`**, or any path that resolves to it, and `build/direct.staging/`.
- ⚠⚠ **A signer other than the pin.** No side-channel digest pinned in
  `FirstPartySigning.SIDE_CHANNEL_SIGNING_CERT_SHA256`, or a `release.json` /
  `signing-cert-sha256.txt` that names another key, or an APK that `apksigner` reads back as signed
  by anything but the pinned key. The APK is read itself, because the file the bucket serves is what
  a fresh install trusts.
- **A directory that changed since the build**: an APK whose SHA-256 or size no longer matches
  `release.json` and `SHA256SUMS`, a missing file, an ABI other than arm64-v8a (in `release.json` or
  in the APK's `lib/`), an unknown app. ⚠ The versionCode is taken from `release.json` (the build read
  it back with `aapt2`); never hand-assemble `build/direct/`.
- **A step backwards**: a `versionCode` lower than the one the manifest offers for that app, the
  same `versionCode` with other bytes, a different signing key than the manifest's (every downloaded
  copy would have to be uninstalled), or a different host.

Then it uploads each APK to `sha256/<hex>.apk` with `Content-Type: application/vnd.android.package-archive`,
`Cache-Control: public, max-age=31536000, immutable` and `Content-Disposition: attachment;
filename="tenshu-<app>-<versionCode>.apk"`, reads each one's size and headers back, downloads each
one and checks it hashes to its key, and only then writes the manifest. ⚠⚠ Objects first, manifest
last: a page built from the manifest links every URL in it. An object already there with the wrong
headers is uploaded again (`REPAIR`); ⚠ a copy already cached as `immutable` keeps the old headers,
so purge that URL by hand in Cloudflare. A hash mismatch stops the run: someone replaced the object,
so suspect the `r2-releases-*` key.

**`store/android-release.json`, schema 1.** Read by the website's download pages; written only by
the script (`scripts/lib/direct_publish.py`, which also checks it: `python3
scripts/lib/direct_publish.py check`). Apps not in a release keep their entries, so publishing one
app leaves the other nine as they were.

```json
{
  "about": "Generated by scripts/android-direct-publish.sh — do not edit. …",
  "schema": 1,
  "base": "https://releases.tenshu.app/sha256/",
  "abi": "arm64-v8a",
  "signingCertSha256": "AB:CD:…",
  "apps": {
    "control": {
      "package": "app.tenshu.control.android",
      "versionCode": 7,
      "versionName": "1.0",
      "abi": "arm64-v8a",
      "signingCertSha256": "AB:CD:…",
      "sha256": "<64 lowercase hex>",
      "bytes": 36909875,
      "filename": "tenshu-control-7.apk",
      "url": "https://releases.tenshu.app/sha256/<sha256>.apk",
      "published": "2026-11-04"
    }
  }
}
```

| Field | Meaning |
|---|---|
| `schema` | `1`. A reader refuses any other value rather than guessing. |
| `base` | The bucket's public prefix; every `url` is `base + sha256 + ".apk"`. |
| `abi`, `signingCertSha256` (top level) | The same for every app (D2; one side-channel key signs all ten), repeated per app so an entry stands alone. The digest is in keytool's colon-separated upper-case form; `apksigner verify --print-certs` prints the same digest as lower-case hex without colons. |
| `apps` | Keyed by the short app name (`control`, `drive`, `maps`, `timeline`, `calendar`, `contacts`, `fit`, `photos`, `home`, `mia`), in that order; an app absent from the map has no download yet. |
| `versionCode`, `versionName` | From the build; the code never goes down for an app. |
| `sha256`, `bytes` | Of the APK, for the page to show beside the download (`shasum -a 256`). |
| `filename` | What the browser saves it as (the object's `Content-Disposition`). |
| `published` | UTC date this entry's bytes were first published; a republish of the same bytes keeps it. |

Tests: `python3 scripts/test_direct_publish.py` (no network: the script runs against fake `aws`,
`curl` and `apksigner`).

### The side-channel key

One key for all ten apps, ours, signing every copy that does not come from Play. Decided on
2026-10-22 (*Which key signs what*); created and pinned 2026-11-06 (steps 1 and 3). **The maintainer
holds it**:

1. `scripts/android-release.sh --init-key --direct` generates it into the Keychain (items
   `android-sidechannel-keystore` and `-password`, alias `sidechannel`) and prints its SHA-256.
2. ⚠⚠ Back it up offline before anything is signed with it. Unlike the upload key, Google cannot
   reset it: losing it means every downloaded install must be uninstalled to take an update
   ([`ops-secret-custody.md`](../proposals/ops-secret-custody.md) D1/D5).
3. Pin the digest in `FirstPartySigning.SIDE_CHANNEL_SIGNING_CERT_SHA256` **and** in the line under
   *Which key signs what*; `FirstPartySigningTest` fails while the two differ.
   Add it to `web/apex/public/.well-known/assetlinks.json` too (`AssetLinksTest` fails until you
   do) and redeploy the apex, or a downloaded Drive's invite links open the browser.
4. ⚠⚠ Ship that pin through **Play** first, to all ten apps. A Play app learns the digest only from an
   update, so the Play users who will install a downloaded app beside them must already hold it.
5. Register it for Android developer verification on all ten packages (Play Console, *Android
   developer verification*, add a key), or a website APK stops installing on certified devices once
   enforcement reaches the user's country. Done 2026-11-06. Check it any time with
   `python3 scripts/lib/check_developer_verification.py`: Google's read-only *Android Developer ID
   Status API* (API key in the Keychain, item `android-developer-id-status-api-key`, project `tenshu`),
   which must answer `REGISTERED` for every package with the pinned digest. ⚠ A key that is not
   registered answers `REGISTERED_WITH_ANOTHER_CERTIFICATE_FINGERPRINT`, not an error: the upload key
   does, because nothing installed carries it.
6. Then build with `--direct` and publish.

⚠⚠ If the key leaks, the old pin must be **replaced**, not kept beside a new one, in a Play release
to all ten apps. `hasSigningCertificate` matches any past signer in an APK's rotation lineage, which is
what keeps a rotated key working, so a kept old pin keeps admitting whatever the leaked key signs.

⚠ It is not the upload key, and must never be: Google re-signs everything it delivers, so the upload
key appears on no installed app, and making it a pinned identity would turn a resettable credential
into a permanent one.

### Universal or arm64-only

Measured 2026-10-31 on the `--direct` dry run (versionCode 900, R8 on, Stripe rail), in MB:

| App | Universal APK | Native libraries | arm64-only (estimate) |
|---|---|---|---|
| Control | 130.7 | 125.4 (ONNX Runtime, MediaPipe, SQLite) | 35.2 |
| Fit | 48.0 | 43.5 (the map renderer) | 20.0 |
| Timeline | 47.7 | 43.5 | 19.7 |
| Maps | 47.1 | 43.5 | 19.0 |
| Drive | 7.3 | 4.4 (SQLite) | 4.0 |
| Calendar | 7.1 | 4.3 | 3.9 |
| Mia | 6.7 | 4.2 | 3.5 |
| Photos | 6.4 | 4.3 | 3.2 |
| Contacts | 6.1 | 4.3 | 2.9 |
| Home | 6.1 | 4.2 | 2.9 |
| **All ten** | **313** | | **114** |

A universal APK carries four copies of every native library (arm64-v8a, armeabi-v7a, x86, x86_64);
Play strips that per device, so a Play user never pays it. The estimate is the APK minus the other
three ABIs' libraries.

**Decided (2026-10-31, D2): arm64-only.** The people who download from us run phones without Google
Play: de-Googled ROMs and Huawei devices, which are arm64. x86 and x86_64 serve emulators and
Chromebooks (which have Play), and armeabi-v7a serves 32-bit-only phones (old devices, some Android
Go). It cuts Control from 131 MB to ~35 MB and the set from 313 MB to ~114 MB (estimates; measure the
first real build). Built: `abiFilters += DIRECT_RELEASE_ABI` on the release build type when
`directDistribution` is set (root `build.gradle.kts`), and `--direct` refuses an APK that carries any
other ABI, or no native library at all (`direct_release.py abi`). `release.json` records the ABI for
the download page. Play bundles stay universal: Play splits them per device. If 32-bit demand
appears, add an armeabi-v7a APK beside it rather than going back to universal; each ABI then needs
its own `versionCode`.

### Updates outside Play

**Decided (2026-10-31, D4 in
[`android-direct-apk-distribution.md`](../proposals/android-direct-apk-distribution.md)): the direct
channel has no update mechanism.** Updating means downloading the latest APK from the download page
and installing it over the old one. Android accepts it because the signer matches; it refuses an
older `versionCode`. No self-updater, no `REQUEST_INSTALL_PACKAGES`, no F-Droid client, no update
check in the app. ⚠ **Amended by D6 (2026-12-12):** Tenshu's own F-Droid repository lists the same
APKs, so a user who adds it to an F-Droid client is offered updates (see *Tenshu's F-Droid
repository* below).

House Rule 9 still moves every app across a schema bump in lockstep, so a user who updates one app
and not another hits the schema-skew fence
([`core-schema-skew-surface.md`](../proposals/core-schema-skew-surface.md) §8.5). On a downloaded copy
that fence must send them to the download page (the proposal's Phase 1 item 11; not built).

⚠ F-Droid's **main repository** is a separate, later channel with its own build (the proposal's
Phase 3). A copy installed from the browser records the system package installer as its installer of
record, so an F-Droid client updating it asks the user once per app.

### Tenshu's F-Droid repository

`https://releases.tenshu.app/fdroid/repo` (D6) lists the APKs `store/android-release.json` names,
nothing else. Publish it **after every direct release**, once that manifest is committed:

```bash
scripts/fdroid-repo.sh --init-key   # once, by the maintainer: the index key (A50) into the Keychain
scripts/fdroid-repo.sh --dry-run    # build into build/fdroid-repo with a throwaway key; no upload
scripts/fdroid-repo.sh              # build, sign, upload, write store/fdroid-repo.json
scripts/fdroid-repo.sh --verify     # the public repository against the committed files
```

Needs fdroidserver (measured with 2.4.6: `pipx install fdroidserver`, or `FDROID=<path>`), Pillow and
the R2 key pair of *Publishing a direct release*. No app is built: each APK is downloaded from the
manifest's URL and must hash to it. The listing (text, icon, feature graphic, screenshots) is the Play
listing, through `fdroid-listing.py`'s F-Droid wording and `play-listing-assets.py`'s images; names,
categories and anti-features come from `fdroid-metadata.py`, so both F-Droid routes say the same.

What the publish step guarantees: the index lists exactly the manifest's APKs (`fdroid_repo.py
check-index`); it is signed only with the key `store/fdroid-repo.json` pins (a different key is
refused: every client would reject it); APKs are uploaded and hashed back before the index, and
`entry.jar`, the clients' entry point, goes last; objects under `fdroid/repo/` that neither the new
index nor the one it replaced names are deleted after it (the previous release's files stay one more
release, for clients still holding the old index). Index files are cached 5
minutes, APKs a day.

`store/fdroid-repo.json` (schema 1, written by the script, read by the download pages):
`address`, `fingerprint` (the index certificate's SHA-256, lower-case hex, what a client pins) and
`versionCodes` (per app; `fdroid_repo.py check` fails while they lag `android-release.json`).
⚠ The address and the key are permanent: changing either means every user removes the repository and
adds it again.
