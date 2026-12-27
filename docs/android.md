# Android operator app

The Kotlin and Jetpack Compose app connects to the same room as the web console with a three-tab **Midnight Indigo-Slate** interface (`Chat`, `Monitors`, `Activity`). It refreshes live state every two seconds while open, and supports optional lock-screen incident notifications over an authenticated WebSocket.

## Build and connect

Use JDK 17, Android SDK Platform 35 and Build Tools 34.0.0. Open `android/` in Android Studio or point `ANDROID_HOME` at your SDK and run the following from the repository root.

```sh
cd android
./gradlew assembleDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk` on Android 8.0 or later.

1. Start the [controller](../README.md#quick-start) or [private monitor](real-hosts.md). Keep the controller on loopback and use a private HTTPS origin reachable from your phone, such as Tailscale Serve.
2. Enter the origin without an API path. Leave the password empty when running without monitoring mode. For monitoring use the operator password. The app remembers only the address. Reconnect after process death or after activity recreation with alerts disabled. The agent token and Sarvam key stay off the phone.
3. In **Chat**, ask live host questions (e.g. *"What's using CPU right now?"*), manage monitors by text, **standby voice input**, or **Hands-free** voice mode (16 kHz mono PCM, hardware echo cancellation, adaptive VAD + barge-in, pauses during approval prompts). Tap **Briefing** (**English** / **Hinglish**) for a spoken summary via Sarvam Bulbul. Use the header **Mute** icon or the animated **Speaking · Tap to stop** pill to silence playback immediately. Answer incoming calls to hear the brief, or tap **Mic**, speak, and tap **Send** or **Discard** (auto-sends at 20 seconds; recording bar stays visible across tabs).
4. In **Monitors**, inspect per-host **CPU / RAM / Disk** gauges and top processes, add checks via the **+ Add** bottom sheet, or tap **Pause** to pause indefinitely or snooze for `15m`, `1h`, or `4h` via `pi-durable`. Review any proposed action and approve or deny within 45 seconds. Replies carry the revision and approval ID from when you started speaking. If another screen changed the incident, review the new state before replying again.

Open **Activity** to see the recovery policy, Prism safety probability bars, `pi-durable` sidecar status, the latest **Detective** investigation brief and active countdown timers, and timestamped audit history. Probability bars appear only for scores returned by the controller. A local rule can block a request even when Prism assigns a low block probability.

Without a server-side Sarvam key, use typed replies and buttons. Audio uses the controller's transcription and speech endpoints and may consume credits. **Leave** disconnects this phone. **Hang up** changes the shared call state.

## Background alerts

Tap **Enable background alerts** on the connected screen. Grant notification permission if prompted. Wait for **Alerts connected**. Incoming incidents use a high-importance call-style notification with `VISIBILITY_PRIVATE` (a redacted `"Incident alert · Unlock to view"` message appears on locked screens so monitor names and details never leak), checking `canUseFullScreenIntent()` on Android 14+ with a heads-up fallback, and re-alerting on missed-call `pi-durable` reminders. Unlock to **Answer** or **Decline**. Nightshift validates the stable `incident_id` and ringing phase before sending either action so heartbeats during unlock never expire a valid tap. A decline pauses the shared call. Repair approvals remain inside the app. Microphone capture still requires an explicit tap.

The ongoing notification reports connection status. Select **Stop alerts** there, tap **Stop** in the app, or **Leave** the room to end monitoring on this phone. If the connection drops, the service clears the alert and retries after 1, 2, 4, 8, 16 and then 30 seconds. It reads the latest snapshot on reconnect. Short incidents resolving during an outage can be missed.

The private demo uses a user-started [special-use foreground service](https://developer.android.com/develop/background-work/services/fgs/service-types) and an authenticated WebSocket at `/api/live` in monitor mode. Allow WebSocket upgrades through your HTTPS proxy. This needs no Firebase project. A process kill or reboot ends the session. Battery restrictions, Doze, notification settings and Do Not Disturb can delay or silence delivery. There is no system dialer, full-screen takeover or continuous voice connection.

## Browser alternative

Start with Chrome on your Android phone. Keep the tab open on the same private HTTPS origin as the laptop. Tap **Enable ringtone** once on the phone and answer incoming calls there. The answering device plays the brief. Both screens show the transcript and approval.

## Choose a channel by the job it must do

- **Hands-free mode** uses an AudioWorklet to detect speech and interrupt playback. After answering, tap **Hands-free** and grant microphone permission. Wait until the confirmation prompt finishes before replying. Switching away from the tab turns off listening.
- **A short voice message** works in a foreground web session. Tap the microphone, speak, then stop. Nightshift sends up to 20 seconds to Saaras with the configured server key. The first version supports a small set of operator phrases. Enable HTTPS for microphone access. Browser scheduling can change after a tab switch or screen lock, and [Chrome on Android may pause MediaRecorder events](https://developer.mozilla.org/en-US/docs/Web/API/MediaRecorder/dataavailable_event).
- **A wake-up call** should go to the normal phone dialer when [Sarvam telephony](https://docs.sarvam.ai/voice-agents/deploy/telephony) is available. Carrier behavior, Do Not Disturb and call filtering still matter. The phone needs no VPN for a normal telephone call. Cloud tools would need a separate, narrowly scoped authenticated callback or outbound relay to reach the controller.
- **A background incoming call** needs delivery when the foreground app is closed. Begin with a visible [high-priority FCM alert](https://firebase.google.com/docs/cloud-messaging/android/message-priority) containing only an opaque incident ID. Fetch the incident after authentication. For actual VoIP, evaluate [Core-Telecom](https://developer.android.com/reference/androidx/core/telecom/package-summary) and [CallStyle](https://developer.android.com/develop/ui/compose/notifications/call-style). Check notification, full-screen and microphone permissions on the target Android version. Start microphone capture only after acceptance. A push alone cannot guarantee a ring.
