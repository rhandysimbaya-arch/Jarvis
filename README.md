# J.A.R.V.I.S.

Voice assistant with an arc-reactor HUD. Android app (WebView HUD + native voice) and a plain web version.

- Brains: Claude, Gemini, Groq (keys are entered in the app's settings, stored only on the device)
- Modes: General and Work (ERC / SOCOTECO-I compliance)
- Native Android voice: wake word "Jarvis" (foreground service), one-shot mic, text-to-speech
- HUD/brain logic lives in `app/src/main/assets/jarvis.html` (also runs in a desktop browser)

## Build
Pushing to `main` runs GitHub Actions and publishes `app-debug.apk` under Releases ("latest").
