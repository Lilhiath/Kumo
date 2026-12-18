# Kumo

**A free, serverless messenger for Android, built on Tor onion services.**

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
Check that the fingerprint matches this one before trusting a signature.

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
    AEAD, and the keys are protected by the Android Keystore.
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
- **Background delivery** depends on Android's battery management. On some
  manufacturers you need to exclude Kumo from battery optimization.
- **Crash reports.** The only thing that can ever leave the phone apart from your
  messages is an optional crash log. It contains no personal data, is encrypted on the
  device with the developer's public key (HPKE), and is sent by email only if you
  choose to after being asked.

## Building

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

## Contributing

Bug reports, ideas and pull requests are welcome. For larger changes, please open an
issue first so we can discuss the approach. See [CONTRIBUTING.md](CONTRIBUTING.md),
including the rules on the use of AI tools.

Security vulnerabilities are the exception: please report them privately as described
in [SECURITY.md](SECURITY.md), not in a public issue.

## License

Kumo is free software, released under the **GNU General Public License v3.0**. See
[LICENSE](LICENSE).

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

### Name and logo

The GPL covers the source code, **not the "Kumo" name and logo**. If you distribute a
modified version, please use a different name, logo and application ID, so that users
are not confused about which app they are installing.
