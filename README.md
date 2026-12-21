# FreePilot Live

Free, open-source voice agent for Android. Talk to it, and it uses your
phone for you: opens apps, searches, plays media, downloads files,
edits photos with Gemini, solves quizzes, sends messages — with a
visible cursor, a small checklist, and verify-before-done at every step.

Created by Zohaib.

## How it works

- **Gemini Live** (bring your own free API key from Google AI Studio)
  listens and decides; deterministic code in the app does the exact
  taps, typing, attach, download and send steps and verifies each one.
- Android **Accessibility Service** reads the screen as a semantic
  element list (no numbered boxes) and performs actions.
- Default model `gemini-live-1`, auto-switches to the next Live model
  on limit/timeout. Speaking is off by default; it works silently and
  reports at the end.

## Setup

1. Install the APK (not on Play Store; allow install from your browser
   or file manager, Play Protect may need to be paused for install).
2. Open the app, paste your own Gemini API key (free from
   https://aistudio.google.com/apikey). The key stays on your phone.
3. Enable the Accessibility Service and overlay permission when asked.
4. Tap Start and speak your task.

## Privacy

Screen content and microphone audio go to Google's Gemini API under
your own key. On the free tier Google may use data to improve its
products — do not use it on banking or OTP screens. No account, no
tracking, no server of ours.

## License and attribution

FreePilot Live is a modified version of
[Mobilerun Portal](https://github.com/droidrun/mobilerun-portal)
by Niels Schmidt / droidrun, licensed under the GNU Affero General
Public License v3.0. This project is likewise AGPL-3.0: if you share
a modified APK, you must also share its source. See [LICENSE](LICENSE).

## Contributing

Issues and pull requests welcome. Please include the in-app log lines
for the failing step. Never commit API keys, keystores, or secrets.
