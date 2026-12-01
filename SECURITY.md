# Security policy

Kumo is a privacy and security tool, so reports about weaknesses are taken seriously
and are very welcome.

## Reporting a vulnerability

Please **do not open a public issue** for security problems.

Report privately in one of these ways:

1. **GitHub private vulnerability reporting** (preferred): open the **Security** tab of
   this repository and choose **Report a vulnerability**.
2. **Email**: kumo.app@protonmail.com

Please include:

- what the issue is and what an attacker could do with it;
- the steps to reproduce it, or a proof of concept;
- the Kumo version (Android Settings → Apps → Kumo, or the Google Play listing) and your
  Android version.

## What to expect

- An acknowledgement within a few days.
- An honest assessment, including "this is not a vulnerability" when that's the case.
- For confirmed issues, a fix in a new release as soon as reasonably possible.
- Credit in the release notes if you'd like it.

Please give a reasonable amount of time to fix the issue before disclosing it publicly.

## Scope

In scope:

- the Kumo Android app in this repository: encryption, key handling, the connection
  and handshake protocol, groups, local storage, backups, and anything that could leak
  messages, contacts, metadata or IP addresses.

Out of scope (please report these to the respective projects):

- the Tor network and Tor itself: https://gitlab.torproject.org/tpo/core/tor
- tor-android: https://github.com/guardianproject/tor-android
- IPtProxy / pluggable transports: https://github.com/tladesignz/IPtProxy
- vulnerabilities in Android itself or in the phone's firmware.

## Supported versions

Only the latest release (on Google Play and on GitHub Releases) receives security fixes.
