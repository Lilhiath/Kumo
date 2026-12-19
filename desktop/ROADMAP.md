# Kumo desktop (Windows / Linux / Mac)

Separate Gradle project inside the Kumo repository (its own wrapper and build, not part of the
Android build). It copies the phone's pure-JVM protocol code from `../app` (task `syncShared`), so
it must stay next to `app/`.

Build / run (from this folder, with Android Studio's JDK):

    $env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
    .\gradlew.bat run        # opens the window
    .\gradlew.bat test       # shared crypto test
    .\gradlew.bat packageMsi # installer (packageDmg on a Mac, packageDeb on Linux)
    .\gradlew.bat packagePortableZip # portable version (build/portable/Kumo-portable-*.zip)

Packaging needs a JDK 21 with jpackage (Android Studio's JBR 25 has none): Gradle's toolchain
picks one up, here ~/.jdks/jbr-21 (JetBrains Runtime, also what ships inside the packages).

## Two downloads, one app

- Installable: MSI per user (no admin: %LOCALAPPDATA%, upgradeUuid fixed), DMG, DEB. Data in the
  user profile; master key in the OS key store (DPAPI / Keychain / libsecret), nothing to type.
- Portable ZIP: same app + an empty `KumoData` folder next to Kumo.exe. That folder switches the
  app to portable mode: all data there (Tor too), master key protected by a passphrase (Argon2id
  64 MiB / 3 passes), so the folder works on any computer (work PC without admin, USB stick).
  KUMO_DATA_DIR=<folder> forces portable mode with `gradlew run`.
- Work PCs: Tor may be blocked by the company firewall (use bridges: Snowflake usually passes), and
  AppLocker may refuse unsigned executables in user folders (code signing: step 5).

## Shared code

`build.gradle.kts` copies pure-JVM files from `../app/src/main/java` at build time (`syncShared`):
today `crypto/Noise.kt` and `crypto/MlKem.kt`. One implementation of the protocol: a change in the
phone app reaches the desktop at the next build. Files that use Android APIs can't be shared as is
(`KeyPair` has its own copy in `src/main/kotlin/com/example/tuio/crypto/KeyPair.kt`).

## Two modes, side by side

The first start asks for one. Since 2026-12 they no longer exclude each other: at most one
desktop account and one linked phone, each in its own tab, both running at once (the tab in the
background still receives and notifies); while one is missing, the "+" tab adds it. One account
per computer on purpose (the user's decision, 2026-12-19). The Android app is unchanged.
"Guida" and "Impostazioni" in the tab bar open full pages over the tabs: the guide is the phone's
guide told for the computer (`GuideScreen.kt`, Italian); Settings has the account's profile (name,
photo, onion address), privacy (read receipts, unused invites), the linked phone, Tor and bridges,
what closing the window does, and information (privacy policy, licenses folder, versions).

### A. "Link my phone" (like WhatsApp Web)
The phone stays the only real device; the PC is a remote screen of it.
1. PC: generates a device key, shows a QR (device key + its own temporary onion address).
2. Phone: Settings -> Linked devices -> scan. Hybrid Noise handshake (X25519 + ML-KEM-768) over Tor.
3. Phone keeps a list of linked devices with an access log (name, first link, every connection,
   from which device) and a "Disconnect" button; a notification says "Kumo is open on a PC".
4. Traffic: the phone streams chat list / messages / attachments on request; sends from the PC
   go through the phone. Nothing is stored in plaintext on the PC (encrypted local cache only).
Needs work in the ANDROID app too (linked-devices screen, pairing, a "desktop" session type in
ConnectionManager) -> that part goes in the Kumo repository as usual.

### B. "New account"
The PC is a full Kumo node with its own identity; contacts add it with an invite like a phone.
Needs on the desktop: Tor (bundled tor binary per OS, controlled like on Android), identity +
keys storage (OS keychain / password-derived key), encrypted database (SQLite + SQLCipher or an
encrypted file store), the peer protocol (PeerProtocol, ConnectionManager logic), chat UI.

## Steps

- [x] 0. Project setup: Compose Desktop window, shared Noise + ML-KEM, test, local git.
- [x] 1. Tor on desktop: start a bundled tor, SOCKS + onion service, status in the window.
  tor from the Tor Project's Tor Expert Bundle (hash-pinned, see build.gradle.kts; until
  2026-12 it came from kmp-tor, whose Tor stopped at 0.4.9.5) run as a child process, driven
  with jtorctl like the phone; data in AppDirs.data (`%APPDATA%\Kumo`, `~/Library/Application
  Support/Kumo`, `~/.local/share/kumo`). TAKEOWNERSHIP: tor exits with the app, even if killed.
  OnionSelfCheck publishes a throwaway onion and reaches it via SOCKS at startup.
  Shared with the phone: Onion.kt, Sha3.kt. Bridges: step 5.
  Reachability (ported from the phone): periodic self-check of the account onion (30 min, 3 after
  a failure) -> republish + NEWNYM after 2 failures -> Tor state reset at next start; NEWNYM after
  3 failed connects (10 min apart); network change / resume from sleep = backoffs cleared.
- [x] 2. Pairing protocol (mode A): QR on PC, scanner + "Linked devices" + access log on the phone.
  Protocol in app/.../link/LinkProtocol.kt (shared). QR = device X25519 key + temporary onion +
  one-time secret; the phone dials it (Noise IK, hybrid PQ) and stores the computer; then the PC
  dials the phone's HIDDEN onion with its device key (ping every 60 s, reconnect with backoff;
  two refusals in a row = removed by the phone). Phone: Settings → Linked computers (in release
  builds since the phone app 1.20.0; the QR text field stays debug-only), Home banner while connected, log of
  linked/connected/disconnected/removed (schema 30, not in backups).
  Dev pairing with an emulator: run with KUMO_DEBUG=1, copy the KUMO_QR line into the debug field.
  State at rest: encrypted since 4a. Anti-coercion: settled in 3a (the PC sees an empty Kumo).
- [ ] 3. Mode A chats: chat list, read, send text, then photos / files, notifications.
  - [x] 3a. Chat list, open a conversation (last 150 messages), send text, mark seen.
    PC sends sub-chats / open / send / seen; the phone (LinkedChatServer) pushes the list and the
    open conversation on every change. Phone side rules: main list only (no hidden, Vault,
    archived), empty list while the anti-coercion decoy is open, never view-once or
    pending-approval messages, send/seen only for chats it served. Nothing stored on the PC.
    The anti-coercion TODO of step 2 is settled this way (decoy = empty Kumo on the PC too).
  - [x] 3b. Photos / voice / files on request, older messages paging.
    get/cancel + data-begin/data/data-end (32 KB base64 chunks, two lanes on the phone so a big
    file doesn't block thumbnails). Thumbnails (480 px) and the photo viewer (1600 px) are JPEGs
    re-encoded by the phone (SafeDecoder): the PC never decodes an image as a contact sent it.
    Voice notes decoded by the phone to 16 kHz mono PCM, played from memory (javax.sound).
    Originals only via "Save..." to a place the user picks (.part then rename), and only where the
    phone allows saving (not view-once, not timed). Images cached in memory only (LRU 120).
    "Load older messages": open with limit (+150 each, max 1500).
    Verified 2026-12-18 with the emulator (PhoneInteropTest KUMO_INTEROP_LINKED, headless): 150
    messages + more, then 161 after "load older"; a desktop Ogg Opus voice note decoded by the
    phone to PCM (3.99 s, right level); messages waiting for approval are never served (0 until
    accepted on the phone).
  - [x] 3c. Desktop notifications, unread count in the title, online state.
    The phone decides what to notify (Notifier.linked): same rules as its own notifications
    (muted chats, text only with previews on, nothing for hidden chats or in the empty Kumo);
    the PC shows it as a tray notification unless that chat is open and the window focused;
    clicking it brings the window back on that chat. Window title / tray tooltip "Kumo (n)".
    1:1 chats carry online (contact connected to the phone) and last seen: header subtitle and a
    green dot in the list. No "typing" indicator: Kumo has none on the phone either.
    Verified: unread in the title; a real notification forwarded by the phone (title = chat name,
    text "New message" because previews are off on the phone; none while that chat is open on
    the phone, by design). The tray popup itself was not looked at (GUI on the user's desktop).
- [ ] 4. Mode B: identity, encrypted storage, invites, 1:1 chats.
  - [x] 4a. Local files encrypted at rest (SecretVault): AES-256-GCM per file (file name as AAD),
    master key kept by the OS for the current user: DPAPI on Windows (master.dpapi, tested),
    login Keychain on macOS (`security`), Secret Service on Linux (`secret-tool`, key via stdin);
    Linux verified with gnome-keyring (2026-12-18); Mac not tried yet. Linked-mode files (device.key, phone.link) sealed on first read
    after the update; a copy of the Kumo folder on another PC/user can't be read.
  - [x] 4b. Identity and encrypted message store on the PC (threat model in SECURITY.md):
      HIDDEN-only identity (no FAST/direct mode: the PC's IP never reaches contacts), keys sealed
      in the vault; SQLCipher 4 database (random raw key in the vault, secure_delete,
      temp_store=MEMORY); onion published with ADD_ONION towards a 127.0.0.1-only listener and
      checked end-to-end through Tor; setup screen (name, sanitized) and account home. The account
      and linked mode excluded each other (until the tabs, see above). Incoming connections are closed unread until 4c.
  - [x] 4c. Invites (QR/link, one-time, 48 h) both ways and the phones' peer protocol (Noise IK +
        ML-KEM, same wire format); 1:1 text chats with delivery/read ticks, edits, delete for
        everyone, disappearing texts; safety code; name-only notifications. Verified end to end
        with the phone app on the emulator over real Tor (PhoneInteropTest, opt-in).
  - [x] 4d. Files and photos both ways (encrypted at rest with per-file keys, hash-verified,
        memory-safe image decoding, Save with Mark of the Web, warning for executables), delete
        contact. Verified with the phone app on the emulator over Tor (photo each way).
  - [x] 4e. Reactions (quick set, one per side), replies with quote, read receipts (off by
        default, opt-in in Info), voice notes played with a pure-Java AAC decoder (MP4 structure
        pre-checked, bounded, watchdog). Verified with the phone app on the emulator over Tor.
  - [x] 4f-1. Groups as a member (the phones' signed group protocol): invites (accept/decline),
        member list trusted only from the inviter/admins, signed chain with a separate group
        signing key, relayed messages only with a valid signature, tree relays, HAVE/WANT sync,
        files, reactions, edits, deletes, mentions shown by name, leave/delete. Verified with the
        phone app on the emulator over Tor (join, signed texts both ways, reply, reaction, leave).
  - [x] 4f-2. Profile photos both ways (PROFILE frame, re-encoded, pure-Java decoding) and voice
        recording (Opus in Ogg, pure Java, in memory only). Verified with the phone app over Tor:
        the phone shows the computer's photo and plays its voice note; the phone's photo arrives.
  - [x] 4f-3A. Creating groups and admin actions on the desktop: invite (max 20, real contacts
        only), cancel invite, join/decline, rename, promote, remove, group photo (GROUP_INFO,
        re-encoded). Verified with the phone app over Tor: the phone joins the computer's group,
        sees its photo, writes, gets the reply and the rename.
  - [x] 4f-3B. Polls (create, vote, results with names, not editable) and "let's add each other"
        between group members (PEER_REQUEST / PEER_ACCEPT, both must ask, unverified contact).
- [ ] 5. Installers (MSI / DMG / DEB) and signing.
  - [x] Per-user MSI (built, not yet installed for a test) and portable ZIP (tried: unlock screen,
    data and Tor inside KumoData).
  - [x] Smaller packages: MSI 95 MB, portable ZIP 94 MB (unpacked 318 -> 171 MB). Runtime with
    16 modules (kumoModules + plugin defaults) and date formats only for it/en/de/fr/es/pt;
    Tor and SQLCipher jars keep only this OS's native binaries (StripForeignNatives transform).
    `testTrimmedRuntime` runs the whole suite on a jlink image with exactly the packaged modules
    (RuntimeModulesTest covers what jdeps can't see). After adding a library: suggestRuntimeModules
    + testTrimmedRuntime. Not yet tried: the GUI itself on the trimmed runtime (needs a person).
  - [x] Bridges for blocked networks: Snowflake, built-in obfs4, custom lines ("Bridge" in the
    status bar), fail-closed, given to Tor only over the control port. lyrebird from the signed
    Tor Expert Bundle 16.0.4, SHA-256 pinned per OS in build.gradle.kts (+19 MB on Windows).
    Verified on Windows with real Tor (obfs4 21 s, Snowflake 34 s), on Linux in Docker (obfs4
    7 s + onion reachable, trimmed runtime). Mac: not tried.
  - [x] Linux (built in Docker, eclipse-temurin:21-jdk pinned by digest, sources copied in):
    .deb (depends on libsecret-tools; own postinst/prerm in packaging/linux, since jpackage's
    failed the install on systems without menus) and portable .tar.gz. Verified 2026-12-18:
    suite + trimmed runtime 55/55, AccountTorTest, Secret Service with a real gnome-keyring
    (opt-in KUMO_SECRET_SERVICE_TEST, own account name), clean Ubuntu 24.04 install / start on
    Xvfb / remove; data folder owner-only (700).
  - [x] Third-party notices in every package (app/resources/legal, task thirdPartyNotices).
  - [x] First release files 0.1.0 in dist/0.1.0 (not in git) with SHA256SUMS-desktop.txt,
    to be GPG-signed by the user (detached .asc); published with the phone release v1.20.0.
  - [ ] Code signing (Windows Authenticode, Apple notarization): needs the user's certificates.
    Options looked at (Dec 2026): SignPath Foundation (free, OSS only), Certum Open Source
    (~25-69 EUR/yr, needs the source published), OV certificate (~130-500 EUR/yr).
