# JARVIS Background Listening & Battery Guidance

## How background mode works
1. Open the app and grant **Microphone** + **Notifications** permissions.
2. Tap **Start BG Listen**.
3. A persistent notification appears (required by Android for microphone FGS).
4. You may leave the app. The service stays alive under the notification.
5. Tap the notification or open the app to speak commands.
6. Tap **Stop** on the notification or **Stop BG** in the app to shut down.

## Important Android 14/15 restrictions
- Microphone foreground services must be started by a **user-visible action**.
- Continuous always-on mic is restricted; OEM battery optimizers can still kill the service after Force Stop or aggressive power saving.
- True offline "Hey JARVIS" wake-word requires an on-device model (Vosk / Porcupine). The current build uses the standard SpeechRecognizer path for reliability and small APK size.
- Never upload continuous microphone audio to the cloud.

## Recommended device settings
- Settings → Apps → JARVIS → Battery → **Unrestricted** (or "Don't optimize").
- Disable battery saver for JARVIS if your manufacturer has aggressive killing (Xiaomi, Oppo, Vivo, Samsung).
- Keep the notification visible; removing it stops the service.

## Privacy
- API key is stored only in app private SharedPreferences.
- No raw audio is stored or uploaded continuously.
- Speech goes to Google Speech Services only when you actively speak (or when using the mic button).
