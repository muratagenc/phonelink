# PhoneLink — your own two-way messaging between a PC and an Android phone

Self-hosted: a small HTTPS server on your PC and an Android app. Programs on the PC send messages (with answer
buttons) to the phone; you reply, tap a button, type or speak back, and the programs read your answers. No cloud
service in between.

```
 programs on the PC ──HTTP (localhost)──▶  phonelink server (port 8790, HTTPS)
                                              │  stores every message (state/phonelink.db, SQLite)
 PhoneLink app  ◀──── long poll ──────────────┘
 PhoneLink app ── replies, button answers, typed/spoken messages ──▶ server ──▶ programs read their inbox
```

## Features
- Notifications with answer buttons and a Reply box; a chat screen; mic input (Android speech recognizer).
- Read new messages aloud (Android text-to-speech), with a **Stop reading** button (v3.0).
- v3.1: security fixes (setup screen only reachable over adb; token required from every client).
- v3.2: font and text size picker; the top bar keeps its size while a message is read aloud.
- v4.0: Settings hold the whole look: theme (follow phone / light / dark), color of your messages, font, text size.
- Works over USB (`adb reverse`), home Wi-Fi, and anywhere through [Tailscale](https://tailscale.com); the app
  tries every address it knows and the server tells it its current addresses on every poll.
- Alerts (rings like an alarm) when the PC has been unreachable for 3 minutes while the phone itself is online.
- Messages typed while offline wait and are sent when the PC is reachable again.

## Parts
| Part | Where |
|---|---|
| Server + CLI | `phonelink/` — `python3 -m phonelink serve | setup | send | inbox | status` (Python 3, standard library) |
| Phone app | `android/` — built without Gradle: `cd android && ./build.sh` → `android/build/PhoneLink.apk` |
| PC assistant (optional) | `phonelink/assistant.py` — answers messages sent "To: pc" with an AI model; needs the author's private helper libraries (`sharedlib`, `claude_cli`), so treat it as an example |

## Security
- HTTPS, TLS 1.3 only, self-signed certificate; the app trusts **only** that certificate (SHA-256 pin).
- A random token (in `~/.config/phonelink/keys.txt`, never in the repo) is required for every request;
  wrong tokens are slowed down. Local programs send it too (read from keys.txt), since `adb reverse` makes the
  phone's own apps look local.
- Pairing (addresses, token, certificate pin) goes over the USB cable only: `python3 -m phonelink setup --phone`
  opens a setup screen protected by `android.permission.DUMP`, which adb holds and other apps on the phone do not.

## Setup
1. PC: `python3 -m phonelink setup` (makes the certificate and token in `~/.config/phonelink/`), then run
   `python3 -m phonelink serve` (for example as a systemd user service). Open port 8790 in your firewall if
   you want home Wi-Fi access.
2. Phone: build and install the app (`cd android && ./build.sh && adb install -r build/PhoneLink.apk`), or
   install `PhoneLink-v3.0.apk` from Releases. Plug the phone in and run `python3 -m phonelink setup --phone`.
3. Anywhere access: install Tailscale on both and sign in to the same account; the server picks up its
   Tailscale address by itself. On Android, set Tailscale as **Always-on VPN** so it comes back after a restart.

## Tests
`python3 -m unittest discover -s tests`

## License
MIT — see LICENSE.
