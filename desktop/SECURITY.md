# Kumo desktop: threat model and security rules

What the desktop app protects, against whom, and the rules every change must keep.
Kept short on purpose: read it before touching storage, Tor, networking or the linked mode.

## Assets
- Identity keys (X25519 Noise key, Ed25519 onion seed) of the desktop account.
- Device key of the linked mode and the link to the phone.
- Messages, contacts, attachments.
- Metadata: who talks to whom, when, from which IP.

## Adversaries and what we do
| Adversary | Defence |
|---|---|
| Network observer, ISP, company proxy | Everything over Tor; Noise IK + ML-KEM-768 (hybrid PQ) end to end. No direct connections: the desktop account is HIDDEN-only (the phone's FAST mode would show the IP). |
| Someone copying the data folder (backup, stolen laptop disk, shared PC) | Every file sealed with AES-256-GCM (SecretVault), message DB with SQLCipher 4; master key held by the OS for this user (DPAPI / Keychain / libsecret) or, portable, by an Argon2id passphrase. |
| Another user account on the same PC | OS key store is per user; files are owner-only where the OS supports it. |
| Malicious contact (crafted images, files, names) | The PC never decodes media as a contact sent them in linked mode (phone re-encodes); names sanitized (no control chars, bounded length); every protocol field bounded. |
| Malware running as the same user while Kumo is open | Out of scope (it can read memory and keystrokes). We only avoid making it easier: no plaintext on disk, secrets wiped from arrays when practical. |

## Rules
1. Nothing secret is written in clear: not keys, not messages, not attachments, not logs.
   SQLite temp data stays in memory (temp_store=MEMORY); deleted rows are overwritten (secure_delete).
2. Plaintext on disk only on an explicit user action ("Save...") to a place the user picks.
3. Never log message contents, names, onion addresses of contacts or keys.
4. Network only through Tor's SOCKS port; local listeners bind 127.0.0.1 only; Tor's control port is
   127.0.0.1 with cookie authentication, and the onion seed is given to Tor only via ADD_ONION
   (never persisted by Tor).
5. Everything received is untrusted: bounded sizes, strict parsing, fail closed.
6. New dependencies only when needed, from well-known projects; crypto from Tink / BouncyCastle /
   SQLCipher, never home-made primitives.
7. Changes to the shared protocol are made in the phone app (one implementation, see syncShared).
8. A key store that can't answer (keyring locked, D-Bus down, DPAPI error) is an error, never
   "no key": a new master key is created only when the store certainly has none and no sealed
   file exists, otherwise every file would become unreadable. Key files are replaced atomically.
9. Dependencies and bundled natives (Tor bundle, Java runtime) are checked for known CVEs before
   every desktop release; the packaged runtime must have the latest Java security update.

## What is not encrypted in the data folder
Someone with the data folder (or the portable KumoData folder) but without the OS key / passphrase
reads no message, contact, name, file, key, PIN or custom bridge. They can see only:
- that Kumo is used, the number, sizes and dates of the sealed files;
- small plain settings: `window.close` (close-to-tray choice), `language`, `bridges.mode`
  (none / Snowflake / obfs4 / meek / WebTunnel / custom, not the pasted lines), `proxy.conf`
  (proxy mode, type, host and port, PAC script address: not the user name or password), `update-check`;
- Tor's own folder `tor/`: guard and consensus state, torrc, control port and cookie (no onion key:
  it is given to Tor only in memory).
Message notifications never carry a name or a text: always "Kumo" with "New message" (the
system keeps them in its history and other programs can read them), so they leak only timing.
An incoming call's notification names the caller only while Kumo is unlocked (never for a hidden
chat that isn't shown, never in the empty Kumo); while locked it says only "Incoming call", and
the call panel over the lock screen has no name and no answer button. A name shown while unlocked
stays in the system's notification history after Kumo locks.
Outside the folder, the OS may keep traces Kumo can't control: files the user saves,
the clipboard, pagefile / hibernation file, and on Windows the recent-programs lists. Uninstalling
doesn't remove the data folder (it stays sealed).

## Peer protocol of the desktop account (step 4c)
- Incoming: Noise IK responder on the loopback listener behind the onion. A key is accepted only if
  it is a known, non-blocked contact or presents a one-time invite token (unused, < 48 h); anything
  else gets no answer at all. At most 16 handshakes at once, 120 s each.
- Outgoing: only to contacts' onions through SOCKS; hybrid post-quantum whenever the contact's
  invite or an earlier handshake said it is supported, and never downgraded afterwards.
- The hello never carries direct addresses ("d"); direct addresses sent by phones are ignored.
- Remote ids must be canonical UUIDs (otherwise the session closes); texts and edits <= 16000
  chars; read receipt batches <= 200; tombstones bounded (500 per contact per week).
- "View once" texts are never stored (a local notice instead); disappearing texts are deleted
  after their time, counted from when the chat is seen (as on the phone).
- Delete-for-everyone removes the text (secure_delete overwrites it); an id deleted before it
  arrives is kept out by a tombstone.
- Not yet supported and ignored (as older phones do): groups, calls, reactions, profile photos.
  Read receipts are never sent.

## Files of the desktop account (step 4d)
- Stored with Tink's streaming AEAD (AES-256-GCM-HKDF, 1 MiB authenticated segments), one random
  key per file kept only in the SQLCipher database; on-disk names are random. Deleting the row
  (contact deleted, delete-for-everyone, timer expired) also deletes the file, and without the key
  any leftover copy is unreadable.
- Incoming data is accepted only for a file we requested, with exactly the announced size and
  SHA-256; anything else is discarded, a mismatch fails the file and closes the session. Max 100 MB,
  free-space margin 200 MB, one transfer at a time per session.
- File names sanitized (no separators, no leading dot, no control/bidi characters); the MIME type is
  inferred locally from the extension, never taken from the sender.
- Images are decoded only by Apache Commons Imaging (pure Java, memory-safe), never by native
  decoders (Skia, libjpeg); header checked first (max 50 megapixels, 16 MB). Thumbnails live in
  memory only. Only JPEG/PNG/GIF/BMP are auto-downloaded (<= 16 MB); other files on request.
- "View once" files are never downloaded.
- "Save..." (desktop account and linked mode alike, SafeFiles) writes through a .part file that
  gets the Mark of the Web on Windows (Zone.Identifier, ZoneId=3) before it is renamed, so
  SmartScreen and Office protections apply. Programs and scripts (.exe, .ps1, .lnk, .url, .chm,
  .iso, macro documents, .sh, .desktop, .AppImage...) need an explicit confirmation. The name
  check ignores trailing dots and spaces (Windows drops them); names lose control and bidi
  characters, path characters, leading dots, and Windows device names (CON, NUL, COM1...)
  get a prefix.
- Requests for files that are not ours in that chat get nothing.
- Notifications never show the text (see above for names).

## Reactions, replies, read receipts, voice notes (step 4e)
- Read receipts are OFF by default (opt-in in Info). When on, only messages seen after that are
  confirmed, never local notices (view once, deleted); turning them off drops the unsent ones.
- Incoming reactions: max 16 chars, control characters close the session (as on the phone);
  format characters other than the emoji joiner are dropped, so no bidi override reaches the
  screen. We only send reactions from the quick set. Reply ids must be canonical UUIDs (else
  ignored); a quote is shown only if that message is in the same chat on this computer.
- Voice notes (AAC in MP4) are decoded only by pure-Java code (jcodec's demuxer and JAAD), never by
  native codecs. Before parsing, every MP4 box must fit in its parent and every sample table must
  hold the entries it declares (no multi-GB allocation from a few bytes); max 16 MB, depth 12,
  4096 boxes, 64 KB frames, 8-96 kHz, 1-2 channels, 30 minutes. Decoded piece by piece straight to
  the sound card (nothing on disk), on its own thread; any error, including OutOfMemoryError,
  marks only that note as unplayable. A watchdog stops playback if the decoder stalls for 5 s
  (residual risk: a decoder stuck in a loop keeps one CPU core busy until the app closes).
  Fuzzed with random, truncated and corrupted inputs (VoiceTest).

## Groups (step 4f, as a member)
- Same signed group protocol as the phones. The desktop joins only after "Accetta"; invites come
  only from real contacts (max 50 pending), names are sanitized (no bidi/control characters).
  Accepting sends my group identity (the account's hidden key, onion key, name) and my group
  signing public key to the inviter only.
- The group signing key is a separate Ed25519 key, created on first use and kept in the
  encrypted vault (account.gsign), never in the database.
- Member lists: the first one only from whoever invited me, after I accepted; later ones only
  from an admin of the current list with a newer epoch. Members who are not my contacts become
  hidden "group peers": reachable only for this group, never shown as chats, their 1:1 messages
  ignored, removed when no group needs them.
- Messages: delivered by a member and written by a member (never "by me"); a present but wrong
  signature drops the message, and anything relayed by someone other than the author needs a
  valid signature. Only verified messages are passed on, exactly as signed. Timestamps are never
  in the future and never before the messages the author had seen. Tombstones for deletions are
  bounded (500 per week per group). View-once media become a local notice, never downloaded.
- Group files: only requested files, from the author, with the announced size and SHA-256, same
  storage and decoding rules as 1:1 files. Uploads only to members who have the message.
- Read receipts in groups follow the same opt-in switch. Leaving tells the others and stops all
  queued traffic for the group; an invite to a group I left is not shown again.

## Polls and "let's add each other" (step 4f-3B)
- A poll is a normal signed group text with the phones' invisible marker, so only its author can
  write it and nobody can change question or options. Edits that touch a poll (or turn a text into
  one) are dropped; a pasted text can't start with the marker (only the poll dialog creates polls).
- Votes (POLL_VOTE) are accepted only directly from a member of an active group I share with them,
  only for a poll in that group, at most 12 indexes read, invalid ones dropped, one vote per member
  (single choice: one index). Only current members' votes are counted. Every member sees who voted
  what, as on the phones; a newer vote of mine replaces the one still waiting to be sent.
- A member who is not my contact can't write to me privately. We become contacts only if BOTH ask
  (PEER_REQUEST); a private message or PEER_ACCEPT counts as their yes only if I had asked. Requests
  are accepted only from hidden group peers sharing an active group with me (at most 4 frames per
  session); the group shown is one of mine, never the name they send. A declined request is not
  shown again for a week. The new contact is Invisible (Tor only) and unverified, with a notice
  asking to compare the safety code.

## Groups as an admin (step 4f-3A)
- Groups created on the desktop start with me as the only admin (my group signing key) and at
  most 20 members including pending invites. Only real, active, unblocked contacts can be
  invited; never hidden group peers.
- A GROUP_JOIN is accepted only from a contact with a pending invite for that group and only if
  the identity key inside equals the key of the Noise session it arrived on, so nobody can join
  in someone else's name. A decline only clears the pending invite. Cancelling an invite also
  drops the invite still waiting in the outbox.
- Every membership change (join, remove, promote, rename) bumps the epoch and sends the new
  member list to every member; a removed member gets the list with the removal flag and all
  traffic queued for them is dropped, and peers no longer needed are deleted.
- Group name and photo (GROUP_INFO): accepted only from an admin of the current list and only if
  newer, versions clamped to "now", at most 40 frames per session. The photo follows the profile
  photo rules (36 KB, 4096 px, decoded by Commons Imaging and re-encoded by us; the length is
  checked before decoding).

## Profile photos and voice recording (step 4f-2)
- Profile photos use the phones' PROFILE frame: exchanged only with real, active, unblocked
  contacts (never hidden group peers), only if newer, versions clamped to "now", at most 8 frames
  per session. A received photo must be at most 36 KB and 4096 px per side; it is decoded only by
  Commons Imaging and re-encoded by us (256 px JPEG): the bytes kept and shown are never the
  sender's. Mine is cropped and re-encoded the same way; ImageIO's disk cache is turned off, so no
  image is written to a temporary file. Photos live in the encrypted database.
- Voice recording opens the microphone only between the mic button and Send/Cancel (leaving the
  chat cancels it), max 15 minutes. Audio is encoded to Opus in memory (Concentus, pure Java) in
  an Ogg container written by our code, and goes straight into the encrypted store: no raw audio
  or temporary file on disk.
- Ogg Opus notes are played with the same rules as the phones' AAC notes (pure-Java decoder,
  16 MB, 30 minutes): one logical stream, CRC checked on every page, packets at most 4 KB,
  OpusHead with 1-2 channels and mapping family 0; anything else is an IOException. Fuzzed with
  truncated, corrupted and random inputs (ProfileVoiceTest).

## Tor bridges (step 5)
- Off by default; "Bridge" in the status bar: Snowflake, Tor Browser's built-in obfs4 or meek
  (meek_lite fronted through a CDN: HTTPS on port 443, for office networks), WebTunnel lines
  pasted by the user (only webtunnel lines are kept), or custom lines. Same choices and validation as the phone: only known transports (obfs4, snowflake,
  webtunnel, meek_lite) or plain "IP:port fingerprint" bridges, printable ASCII, one per line, at
  most 20, so a pasted line can't add other Tor options.
- Fail-closed: once bridges are chosen Tor never starts without them. No valid line, lyrebird
  missing, or custom bridges not readable (portable version still locked) = Tor stays off with
  the reason shown; it never falls back to direct Tor.
- Bridges are given to Tor over the control port after it starts with DisableNetwork 1: they are
  never in the torrc on disk. The custom lines are sealed in the vault; only the mode is a plain
  file (Tor needs it before the unlock). Tor itself remembers the bridge it used as entry guard in
  its state file (data folder), as Tor Browser does.
- tor, its GeoIP files and lyrebird (the pluggable transports) come from the Tor Project's Tor
  Expert Bundle, the same tor Tor Browser ships: the build downloads the bundle of the OS being
  built and checks it against a SHA-256 pinned in build.gradle.kts, copied from the release's
  sha256sums file after verifying its GPG signature (Tor Browser Developers,
  EF6E 286D DA85 EA2A 4BA7 DE68 4E2C 6E87 9329 8290); a mismatch stops the build. Only tor, its
  libraries (Linux), GeoIP, lyrebird and the license texts are taken. To update: new version +
  new hashes, after checking the signature again. Bump it with every Tor Browser release that
  fixes tor or OpenSSL (Tor security releases are announced on forum.torproject.org).
- A data folder from an older version that still has kmp-tor's extracted tor (tor-bin) gets it
  deleted at startup.
- Tor is started from lyrebird's folder and runs it with a relative path, so spaces in the install
  path are harmless (Tor splits that option on spaces). Verified: bootstrap through obfs4 (21 s)
  and Snowflake (34 s), own onion reachable, nothing about bridges in the torrc (BridgesTest).

## Proxy in front of Tor (office networks)
- Off by default; "Proxy" in the status bar and Settings: the system proxy (Windows: Internet
  per-user settings via WinHTTP (tor/WinProxy.kt): the auto-config script, then automatic
  discovery (WPAD), then the fixed proxy, as Windows does; reg.exe as fallback; elsewhere
  https_proxy/http_proxy/all_proxy), a manual one (HTTP CONNECT, SOCKS5, SOCKS4), or a PAC
  script address (e.g. proxy.example/proxy.pac; an address with a '/' typed as a manual proxy
  moves there). The script is run by Windows (WinHttpGetProxyForUrl, out of Kumo's process) for
  https://www.torproject.org/, a fixed URL, so the script's server learns nothing about contacts;
  if WinHTTP can't answer, Kumo reads the first PROXY entry itself (no JavaScript is run in Kumo),
  optional user name and password (Basic / SOCKS5 auth; NTLM and Kerberos are not supported by
  Tor).
- Tor gets it as HTTPSProxy / Socks5Proxy / Socks4Proxy over the control port, never in the
  torrc, and passes it to lyrebird (TOR_PT_PROXY), so obfs4, meek and WebTunnel go through it.
  Without bridges and with an HTTP proxy Tor is limited to port 443 (ReachableAddresses).
- With a user name and password Tor gets a local relay instead (tor/ProxyRelay.kt, 127.0.0.1,
  random 48-hex-digit credential checked in constant time, at most 64 tunnels): Tor writes the
  proxy credentials unescaped into the URL it gives lyrebird, so a password with a space, '@',
  ':', '/' or '%' broke the bridges (verified: lyrebird exits). The relay adds the real
  credentials upstream (HTTP CONNECT Basic, or SOCKS5 RFC 1929), so they stay in Kumo's memory
  and never reach Tor, lyrebird or their environment; other local programs can't use the relay
  without the random credential. It only copies tunnel bytes, it never reads them.
- The proxy sees only TLS/obfuscated connections to Tor relays or bridges (or the CDN for meek,
  an ordinary website for WebTunnel): never what Kumo sends or to whom.
- Fail-closed: a manual proxy that is invalid, a PAC script that can't be read, or credentials
  sealed in a locked portable vault, keep Tor off (a script answering DIRECT connects directly); Tor never goes around a chosen proxy (ProxyTest: with a proxy that refuses
  everything Tor stays offline). The system mode with no proxy configured on the computer
  connects directly, as the computer does.
- Host, port and type are a plain file (the network sees them); user name and password are
  sealed in the vault. The auto-config script, if any, is downloaded directly from where Windows
  reads it (normally an intranet server), before Tor starts, with a generic User-Agent and
  nothing about Kumo; it is only searched for a PROXY entry, no JavaScript is run.
- Only the transports the chosen bridges use are registered with Tor: Tor holds every bridge back
  until all its transport programs are up, and Snowflake refuses a proxy (lyrebird PROXY-ERROR),
  so it was restarted forever and kept meek/obfs4 waiting. Snowflake with a proxy is refused with
  a message instead.
- Verified with real Tor through a local CONNECT proxy that allows only port 443 and asks for a
  password with a space, '@', '/', '%' and ':': direct Tor 6 s, built-in obfs4 26 s (only the
  443 bridges get through), built-in meek 89 s, every connection through the proxy (ProxyTest,
  KUMO_PROXY_TEST=direct|meek|obfs4). WebTunnel uses the same lyrebird path; no built-in
  WebTunnel bridge exists to test it automatically.

## Staying reachable (Tor self-check, ported from the phone)
- The account reaches its own onion through Tor, as a contact would: at startup, then every 30
  minutes (3 after a failure); a contact who reached us in the last 30 minutes counts as proof,
  so no probe. Two failures in a row: the onion service is republished (same address, new
  introduction points) and Tor gets NEWNYM. Still unreachable after that: Tor's state file (guards)
  is deleted at the next start, as the phone does; keys, contacts and messages are untouched, and
  the network cache stays. Guards are not rotated for any other reason, to keep the exposure to
  new entry relays as low as Tor's defaults. PathBiasDropGuards stays off (it made things worse on
  the phone).
- NEWNYM after 3 failed Tor connections (contacts or linked phone), at most once every 10 minutes.
  It only affects new circuits and clears cached descriptors; open sessions are not touched.
- Failures without a usable network (no routable interface, or Tor's network-liveness down) are
  never counted, so being offline never republishes or rotates anything.
- Network change / resume from sleep is detected locally (interfaces and wall clock every 20 s,
  no traffic): retry backoffs are cleared, NEWNYM, self-check one minute later. Only a hash of
  the interface addresses is kept in memory; nothing about the network is logged or stored.
  Verified with real Tor: reachable, republish + NEWNYM, reachable again (AccountTorTest).

## Smaller packages (runtime and native binaries)
- The packaged Java runtime has only the 16 modules Kumo uses (no javac, JMX, RMI, HTTP
  server, debugger agents, scripting): less code that could be abused on the user's machine.
- The SQLCipher jar ships only this OS's native binaries; foreign ones are removed at
  build time. Only entries under the libraries' native folders are dropped, and a signed jar
  stops the build instead of being rewritten. The binaries kept are byte-for-byte the originals.

## Videos (sandboxed decoder)

Decoding video is the riskiest thing a messenger does with data from strangers: video codecs are
large native C code, and crafted files are a classic exploit path. Photos and voice notes are
decoded in pure Java for this reason; for video there is no usable pure-Java decoder, so:

- The decoder is FFmpeg built by us from the official tarball (SHA-256 pinned in build.gradle.kts
  after checking the GPG signature of the FFmpeg release key) with `--disable-everything` plus only
  the MOV/MP4 demuxer, the H.264 / H.265 / MPEG-4 / AAC / Opus / MP3 / AMR decoders and the pipe
  protocol (tools/ffmpeg/build.sh). No network, no file protocol, no devices, no external
  libraries: much less code to attack than a full build. LGPL 2.1+.
- It never runs inside Kumo. It is a separate process in a sandbox (media/Sandbox.kt):
  Windows: AppContainer with no capabilities (no user files, no network, not even loopback), in a
  Job Object (killed with Kumo, no child processes, 1.5 GB memory cap, no clipboard/desktop),
  empty environment. Linux: bubblewrap with all namespaces unshared, an empty filesystem holding
  only the static decoder, no capabilities. No sandbox available (macOS, Linux without bubblewrap)
  = no playback: the video can only be saved.
- The container is parsed first in Kotlin (media/Mp4.kt): box sizes checked, only ftyp, moov and
  mdat passed on, the index moved first when it is at the end. The decoder gets the decrypted
  stream on stdin and returns raw BGRA frames / 48 kHz PCM on stdout, at a size Kumo chooses.
- The plaintext is never written to disk: attachments are read through Tink's seekable
  decrypting channel (each 1 MiB segment authenticated), phone videos are kept in memory (up to
  300 MB). Two decoder processes (picture, sound) each get their own reader.
- "View once" videos are playable too; closing the player deletes them, as for photos.

Limits: a decoder exploit still runs code inside the sandbox (it could show wrong frames or burn
CPU until the window is closed); a sandbox escape needs a second, OS-level bug.

## Shared locations and wallpapers

- A location is a normal message (end-to-end encrypted, signed in groups) in the phone's format:
  the same Locations.kt is compiled into both apps. It can't be edited, and an edit can't turn a
  text into one (checked on send and on receipt).
- The computer has no GPS: the user searches an address or moves the map. Map tiles
  (tile.openstreetmap.org) and place search (nominatim.openstreetmap.org) go ONLY through Tor
  (net/TorHttp.kt): the host name is handed to Tor unresolved (no local DNS lookup; a test checks
  the SOCKS request carries the domain name), the TLS certificate and host name are checked, no
  cookies, cache or Referer, an app-only User-Agent. Tor not ready = no request at all.
- Tiles are kept only in memory (at most 300) and never written to disk. OSM policies followed:
  2 tile connections kept open, search only on request, at most 1 Nominatim request per second,
  attribution on every map. Responses are bounded (300 KB per tile, 512 KB per search).
- "Apri su OpenStreetMap" goes through the usual link dialog, which warns that the browser does
  not use Tor.
- Wallpapers are local settings, never sent. A chosen image is decoded with the same limits as
  photos, downscaled to 2400 px, re-encoded as JPEG and stored encrypted like an attachment; it
  is deleted when replaced or when the contact is deleted. The original file is not touched.

## Update check

- Packaged builds ask GitHub's public release list (api.github.com, last 10 releases) 30 s after
  Tor is online and then once a day, ONLY through Tor (TorHttp as above). Nothing about the
  account, contacts or this computer is sent; the User-Agent names only the app and its version.
- Kumo never downloads or installs anything: the popup offers the release page (only a
  github.com/Lilhiath/Kumo/releases link is ever offered), opened in the browser after the usual
  warning that the browser does not use Tor. The files are checked by the user with the signed
  SHA256SUMS-desktop.txt.
- Off switch in Settings > Aggiornamenti; "skip this version" and the switch are a plain file
  (update-check) in the data folder. Not shown over the lock screen.

## Voice calls

- Same wire format as the phone (CALL_OFFER/RINGING/ACCEPT/END/AUDIO inside the Noise session of
  the contact): voice is end-to-end encrypted like messages and goes only over the existing
  peer link (Tor, or direct only if that contact's link already is). No server, no new port.
- Only 1:1 contacts (kind CONTACT, not blocked, calls not switched off for them) can call;
  others get "declined", and frames from group members or linked devices are ignored. Signals are handled one at a time, in order; audio for any call id
  other than the active one is dropped.
- Received voice is decoded in pure Java (Concentus Opus, or μ-law): no native decoder sees
  network data. Packets are bounded (size, Opus sub-packets, decoded samples) and a malformed one
  is dropped, never retried. The playout buffer is the phone's JitterBuffer, bounded in time.
- Opus is constant bitrate and a muted microphone sends silence at the same pace, so packet
  sizes and timing don't reveal when someone speaks.
- The microphone is opened only while a call is active and closed when it ends. Audio is never
  written to disk or logged; diagnostics are counters and levels only.
- While locked, an incoming call notifies "Chiamata in arrivo" (title "Kumo" for hidden
  contacts) and is answered after unlocking. With the duress PIN, calls are answered "busy" and
  logged as missed, so nothing rings in front of the coercer.
- No echo cancellation on the computer: the UI tells the user to use headphones.
- Video is not offered by the computer (the phone falls back to voice only).