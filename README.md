# PhoneLink v2.0 — your own two-way messaging between a PC and an Android phone

Self-hosted: a small HTTPS server on your PC and an Android app. Programs on the PC send messages (with answer
buttons) to the phone; you reply, tap a button, type or speak back, and the programs read your answers. No cloud
service in between.

```
 programs on the PC ──HTTP (localhost)──▶  phonelink server (port 8790, HTTPS)
                                              │  stores every message (state/phonelink.db, SQLite)
 PhoneLink app  ◀──── long poll ──────────────┘
 PhoneLink app ── replies, button answers, typed/spoken messages ──▶ server ──▶ programs read their inbox
```

## Features (v2.0)
- Notifications with answer buttons and a Reply box; a chat screen; mic input (Android speech recognizer).
- Read new messages aloud (Android text-to-speech).
- Works over USB (`adb reverse`), home Wi-Fi, and anywhere through Tailscale.
- Messages typed while offline wait and are sent when the PC is reachable again.
- New in v2.0: rings like an alarm when the PC has been unreachable for 3 minutes while the phone itself is online; one "PC is back" note when it answers again.
- v2 fix: the app keeps the PC's Tailscale address (merges addresses instead of replacing them).

This is an older version, kept for reference. The current version is on the `main` branch.

## Parts
| Part | Where |
|---|---|
| Server + CLI | `phonelink/` — `python3 -m phonelink serve | setup | send | inbox | status` (Python 3, standard library) |
| Phone app | `android/` — built without Gradle: `cd android && ./build.sh` → `android/build/PhoneLink.apk` |
| PC assistant (optional) | `phonelink/assistant.py` — answers messages sent "To: pc" with an AI model; needs the author's private helper libraries (`sharedlib`, `claude_cli`), so treat it as an example |

## Security
- HTTPS, TLS 1.3 only, self-signed certificate; the app trusts **only** that certificate (SHA-256 pin).
- A random token (in `~/.config/phonelink/keys.txt`, never in the repo) is required for phone requests.
- **Known issues in this version, fixed in v3.1 — use v3.1 or later:** (1) any app on the phone can send new
  pairing data (addresses, token, pin) to the app's main screen; (2) the server trusts 127.0.0.1 without the
  token, and with `adb reverse` the phone's own apps reach it as 127.0.0.1.

## Setup
1. PC: `python3 -m phonelink setup` (makes the certificate and token in `~/.config/phonelink/`), then run
   `python3 -m phonelink serve` (for example as a systemd user service). Open port 8790 in your firewall if
   you want home Wi-Fi access.
2. Phone: build and install the app (`cd android && ./build.sh && adb install -r build/PhoneLink.apk`), or
   install the APK from this version's release. Plug the phone in and run `python3 -m phonelink setup --phone`.
3. Anywhere access: install Tailscale on both and sign in to the same account; the server picks up its
   Tailscale address by itself. On Android, set Tailscale as **Always-on VPN** so it comes back after a restart.

## Tests
`python3 -m unittest discover -s tests`

## License
MIT — see LICENSE.
