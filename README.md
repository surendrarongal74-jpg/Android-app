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
