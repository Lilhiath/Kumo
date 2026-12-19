# Kumo

**A free, serverless messenger for Android and computers, built on Tor onion services.**

Kumo has no servers and no accounts. Messages, photos, files, groups and calls go
directly from phone to phone, end-to-end encrypted. No phone number, no email, no
sign-up: your identity is a key pair created on your device.

- Website: https://kumo-messenger.netlify.app
- Google Play: https://play.google.com/store/apps/details?id=app.kumo.messenger
- Privacy policy: https://kumo-messenger.netlify.app/privacy.html

Free, no ads, no analytics, no trackers, no data collection.

## Install

- **Google Play:** https://play.google.com/store/apps/details?id=app.kumo.messenger
- **APK:** from [GitHub Releases](https://github.com/Lilhiath/Kumo/releases). Most phones
  need the `arm64-v8a` file; older 32-bit phones need `armeabi-v7a`. To get updates
  automatically, add this repository to [Obtainium](https://github.com/ImranR98/Obtainium).

The APKs on GitHub are signed with a different key than the Google Play version, so you
cannot update one with the other: to switch, uninstall first (make an encrypted backup
in *Settings* before doing so). Each release lists the SHA-256 fingerprint of the signing
certificate, so you can verify the APK (for example with
[AppVerifier](https://github.com/soupslurpr/AppVerifier)).

### Kumo for computers (Windows, Linux)

From 1.20.0 the [GitHub Releases](https://github.com/Lilhiath/Kumo/releases) also carry Kumo
for computers (`.msi` / portable `.zip` for Windows, `.deb` / portable `.tar.gz` for Linux).
The computer downloads are listed in `SHA256SUMS-desktop.txt`, signed with the Kumo release key:

```
Kumo release signing <kumo.app@protonmail.com>
A945 6B0C 08B9 EFA0 62C2  1418 63B4 8742 1617 7985
```

The key is attached to each release and on [keys.openpgp.org](https://keys.openpgp.org).
Check that the fingerprint matches this one before trusting a signature:

```sh
gpg --import Kumo_release_signing_*.asc
gpg --verify SHA256SUMS-desktop.txt.sig SHA256SUMS-desktop.txt
sha256sum -c --ignore-missing SHA256SUMS-desktop.txt
```

On a computer Kumo works in two ways. The first start asks for one; the **+** tab adds the
other later, and each runs in its own tab at the same time:

- **Linked to your phone:** scan a QR code with the phone (*Settings → Linked computers*)
  and the computer shows and writes the phone's chats. The phone stays the only identity
  and must be online; you can unlink the computer from either side.
- **Its own account:** the computer becomes an independent Kumo, with its own identity,
  that works with the phone off. Contacts add it with an invite link. It always uses
  Invisible mode: it never connects directly, so it never reveals its IP address.
  A computer can hold several accounts. Their addresses and keys are unrelated, but
  they share one Tor and are online at the same times, so a contact of two of them could
  guess they belong to the same person.

Closing the window can quit Kumo or leave it running in the notification area, where
messages keep arriving; Kumo asks the first time, and the tray icon's menu changes it.

The installable versions keep the master key of the local files in the system key store
(Windows DPAPI, the Secret Service keyring on Linux). The portable versions keep their data
in the `KumoData` folder next to the app and protect it with a passphrase, so they can run
from a USB stick. On Linux the `.deb` needs `secret-tool` (`libsecret-tools`, installed as a
dependency) and a running keyring (GNOME Keyring, KWallet with Secret Service).

---

## How it works

- **No servers.** Each phone runs an embedded Tor client
  ([tor-android](https://github.com/guardianproject/tor-android)) and publishes its own
  v3 onion service. Contacts connect to each other directly.
- **Two connection modes per contact, with separate keys:**
  - **Invisible**: always through Tor. Nobody, not even the contact, learns your IP address.
  - **Fast**: phones connect directly when possible (the contact can see your IP),
    with the onion service as a fallback.
- **Adding contacts:** in person with a QR code, or remotely with a one-time invite
  link. Both sides can compare a 6-symbol safety code to rule out a man in the middle.
- **Encryption:**
  - in transit: `Noise_IK_25519_ChaChaPoly_SHA256`, with fresh keys for every connection;
  - at rest: the database is encrypted with SQLCipher, attachments with Tink streaming
    AEAD, and the keys are protected by the Android Keystore. On a phone whose Keystore
    doesn't work, Kumo refuses to create an account rather than keep keys unprotected.
- **Groups** of up to 20 people, without servers, with signed messages.
- **Also:** voice calls (beta), disappearing and view-once messages, an encrypted local
  backup, and optional Tor bridges (obfs4 / Snowflake via
  [IPtProxy](https://github.com/tladesignz/IPtProxy)) for censored networks.
- **Defaults:**
  - images are decoded in an isolated process;
  - GPS and metadata are stripped from photos;
  - screenshots are blocked;
  - notifications show no content.

## Security model and known limitations

Please read this before relying on Kumo:

- **No independent security audit has been done yet.** Reviews and reports are very welcome.
- **Development.** Kumo was developed with help from an AI assistant (Claude); all changes
  were reviewed and tested by the developer.
- **No store-and-forward.** There is no server to hold messages, so they are delivered
  when both phones are online.
- **Fast mode reveals your IP address to your contact.** Use Invisible mode when that
  matters.
- **Tor means higher latency.** Voice calls in particular are worse than on mainstream apps.
- **Kumo for computers is newer** than the phone app and less tested. A computer is only
  as safe as the account and the system it runs on: anyone who can use your unlocked
  session can read the chats it shows. Its own notes are in
  [desktop/SECURITY.md](desktop/SECURITY.md).
- **Background delivery** depends on Android's battery management. On some
  manufacturers you need to exclude Kumo from battery optimization.
- **Crash reports.** The only thing that can ever leave the phone apart from your
  messages is an optional crash log. It contains no personal data, is encrypted on the
  device with the developer's public key (HPKE), and is sent by email only if you
  choose to after being asked.

## Building

The repository holds two separate Gradle projects:

| Folder | Contents |
|---|---|
| `app/` | the Android app (built from the repository root) |
| `desktop/` | Kumo for computers, Compose Multiplatform (built from `desktop/`) |

The computer app reuses the phone's pure-Kotlin protocol code (Noise, ML-KEM, onion
addresses, safety codes, the link protocol): its `syncShared` task copies those files from
`app/` at build time, so the two always speak the same protocol.

### Android app

Requirements:

- Android Studio (recent version) with Android SDK Platform **37.2** (`compileSdk 37.2`).
- JDK 17 or newer (the JDK bundled with Android Studio works). The Gradle wrapper
  downloads Gradle itself and verifies its checksum.

```sh
./gradlew :app:assembleDebug        # debug APK
./gradlew :app:testDebugUnitTest    # unit tests
```

Notes:

- Debug builds include developer-only tools (demo data, a test crash button) that do
  not exist in release builds.
- The code namespace is `com.example.tuio` (historical); the application ID is
  `app.kumo.messenger`.

Project layout (under `app/src/main/java/com/example/tuio/`):

| Package | Contents |
|---|---|
| `crypto` | identities, Noise handshake, backup encryption |
| `net` | Tor runtime, connections, calls, notifications |
| `data` | encrypted database, repository, groups, attachments |
| `ui` | Jetpack Compose screens |
| `security`, `diag`, `media` | app lock, crash log, media processing |

The `store/` folder contains the Google Play listing assets.

### Kumo for computers

Requirements: a JDK 17 or newer to run Gradle, and a **JDK 21 with `jpackage`** for the
packages (Gradle's toolchain finds it; the JetBrains Runtime 21 is what ships inside the
Windows packages). Tor, its GeoIP files, the bridge transport (lyrebird) and the native
license texts come from the Tor Project's Tor Expert Bundle (the tor of Tor Browser),
downloaded at build time and checked against a pinned SHA-256.

```sh
cd desktop
./gradlew run                  # open the app
./gradlew test                 # tests
./gradlew packageMsi packagePortableZip    # Windows: installer and portable .zip
./gradlew packageDeb packagePortableTar    # Linux: .deb and portable .tar.gz
```

The Linux packages are built and checked in Docker with the scripts in
[`desktop/tools/linux-docker/`](desktop/tools/linux-docker/) (build, real Tor, keyring,
install on a clean Ubuntu). The UI of the computer app is in Italian for now.

## Contributing

Bug reports, ideas and pull requests are welcome. For larger changes, please open an
issue first so we can discuss the approach. See [CONTRIBUTING.md](CONTRIBUTING.md),
including the rules on the use of AI tools.

Security vulnerabilities are the exception: please report them privately as described
in [SECURITY.md](SECURITY.md), not in a public issue.

## License

Kumo is free software, released under the **GNU General Public License v3.0**, both the
Android app and Kumo for computers. See [LICENSE](LICENSE).

Kumo uses third-party components under their own licenses:

- Tor (BSD-3-Clause), with OpenSSL (Apache-2.0), libevent (BSD-3-Clause), Zstandard
  (BSD-3-Clause) and zlib (zlib license) compiled in;
- tor-android and jtorctl (BSD-3-Clause);
- IPtProxy (MIT), with lyrebird (BSD-2-Clause and GPL-3.0), Snowflake (BSD-3-Clause)
  and the Go standard library (BSD-3-Clause);
- SQLCipher (BSD-3-Clause), with LibTomCrypt and SQLite (public domain);
- Google Tink, ZXing, ZXing Android Embedded, AndroidX, Jetpack Compose, Media3 and
  Kotlin (Apache-2.0).

The full license texts ship inside the app (*Settings → Legal notes → Open source
licenses*) and are in [`app/src/main/assets/licenses/`](app/src/main/assets/licenses/).

Kumo for computers ships its own notices (`THIRD_PARTY_NOTICES.txt` and the license texts
in the app's `legal` folder), generated at build time from the libraries it bundles:
Compose Multiplatform and Skia, Tor (from the Tor Expert Bundle) with OpenSSL, libevent,
zlib and lyrebird,
JNA, and the Java runtime. The texts that are not inside the libraries are in
[`desktop/legal/`](desktop/legal/).

### Name and logo

The GPL covers the source code, **not the "Kumo" name and logo**. If you distribute a
modified version, please use a different name, logo and application ID, so that users
are not confused about which app they are installing.
