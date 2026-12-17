# 🪂 FreeFall — say it, your Android phone does it

An open-source voice agent for Android in the spirit of OpenAI's Skydive: speak a command in any language and FreeFall taps, types and scrolls through your apps until it's done. Free AI, no API key.

## What it borrows, and from where
| Idea | Source | How FreeFall does it on Android |
|---|---|---|
| Act before you finish talking; safe actions first, risky ones behind a 3-second countdown | Stardive (DanielOu1208/stardive, iPhone) | An app named in your command opens instantly, before the first AI call; send / pay / delete / post / book get a cancellable 3-second countdown |
| Plain action lines (`tap 12`, `type "hi"`, `open "Maps"`) over a numbered element list | Stardive | Same protocol, read from Android's accessibility tree, so fast text models work (no screenshots to upload) |
| Many free AI tiers behind one call, automatic failover | FreeLLMAPI (tashfeenahmed/freellmapi) | Built into the app: keyless routes (Kilo Gateway, OVHcloud, LLM7) raced in parallel, fastest answer wins, rate-limited routes cool down, speed is learned per route |
| Keyless start | freellmpool (0xzr/freellmpool) catalog | Model ids taken from its Dec 2026 verified keyless list |
| Floating button over any app, no root, no PC | Mika / Mode / Jarvis (Android agents) | Accessibility overlay bubble + status "island" |

## What's new in 2.1
- **Hands-free sessions.** Tap 🪂 once and keep talking: FreeFall does a task, says the result, and listens for the next command. It stays on until you tap 🪂 again, tap End, or say "stop" (also "bas", "ఆపు", "रुको"…). Switch off "Keep listening" in settings for one-command-per-tap.
- **Hears you better.** Waits 1.8 s of silence before deciding you've finished (2.0 cut you off after 0.7 s), uses the recognizer's alternative transcripts, defaults to Indian English on Indian English phones, and knows more spoken app names (insta, phone pe, whats up…).
- **Understands follow-ups.** "search cats" after "open Instagram" searches inside Instagram: the AI knows which app is on screen and what you asked last.
- **Instant "open X".** Opening an app needs no AI, so it's ready for the next command right away.

## What's new in 2.0
- **Understands before acting.** Your command (any language) is turned into a clear task, the app to use, steps and a "finished when" check. If it's ambiguous, FreeFall asks instead of guessing.
- **No more loops.** One AI model drives a whole command (v1 switched models every step). Repeating the same action on the same screen is refused, a screen seen too often forces a new approach, 3 steps with no change trigger Back, and if it's still stuck it stops and says where.
- **Does only what you said.** Apps open early only for "open X" commands (v1 opened any app whose name appeared in the sentence), strong models are tried before weak ones, and actions on elements that aren't on screen are rejected before anything is tapped.
- **Never operates itself.** FreeFall's own screens are hidden from the agent, so it can't tap its own mic button and restart the same command.
- **Enter no longer taps a random corner.** It presses the keyboard action or a real Search/Send button.
- **New design.** Setup checklist, big mic, type bar with example chips, a Recent list showing what was understood and every step taken (with Run again), a bubble that turns red while working (tap to stop) and snaps to the edge, and a two-line status island.

## Speed
- Text-only screen reading (no image upload) and 1–3 actions per AI call.
- Hedged requests: the best route starts at once, a second joins after 1.1 s, first valid answer wins (keyless routes answered in 0.9–2.1 s in testing).
- Waits for the UI to settle (≈250–600 ms) instead of fixed sleeps.

## Languages
Speech uses your phone's recognizer (100+ languages: Telugu, Hindi, Tamil, Kannada, Malayalam, Bengali, Marathi, Urdu, Arabic, Chinese, Japanese, Spanish…). The AI replies and speaks results in the language you used.

## Install
1. Download `FreeFall.apk` from the latest Release and install it (allow "Install unknown apps").
2. Open FreeFall → Turn on phone control → Accessibility → FreeFall → On.
3. Allow the microphone.
4. Tap the 🪂 bubble in any app and speak.

## Optional AI capacity
Paste free keys (Groq, Gemini, OpenRouter, Cerebras) or point it at your own FreeLLMAPI server (`http://<pc-ip>:3001/v1` + `freellmapi-…` key). Keys stay on the phone.

## Build
Push to `main` → GitHub Actions builds the APK and publishes a Release. Locally: `gradle :app:assembleRelease` with JDK 17 + Android SDK 34.

## Privacy
Keyless free routes may log prompts. Don't dictate passwords or card numbers. Nothing runs until you speak.
