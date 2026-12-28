# Android operator app

The Kotlin and Jetpack Compose app connects to the same room as the web console with a three-tab **warm beige and light-brown** interface (`Chat`, `Monitors`, `Activity`) matching the web console's light default theme. It refreshes live state every two seconds while open, and supports optional lock-screen incident notifications over an authenticated WebSocket.

## Build and connect

Use JDK 17, Android SDK Platform 35 and Build Tools 34.0.0. Open `android/` in Android Studio or point `ANDROID_HOME` at your SDK and run the following from the repository root.

```sh
cd android
./gradlew assembleDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk` on Android 8.0 or later.

1. Start the [controller](../README.md#quick-start) or [private monitor](real-hosts.md). Keep the controller on loopback and use a private HTTPS origin reachable from your phone, such as Tailscale Serve.
2. Enter the origin without an API path. Leave the password empty when running without monitoring mode. For monitoring use the operator password. The app remembers only the address. Reconnect after process death or after activity recreation with alerts disabled. The agent token and Sarvam key stay off the phone.
3. In **Chat**, type a question or tap the microphone at the left of the message field. It stays visible with the keyboard open. Grant microphone access, speak, then choose **Send** or **Discard**. **Stop** ends the recording early and keeps it on the phone until you decide. At 20 seconds recording stops and waits for your choice. Leaving the app discards unfinished clips.
4. In **Monitors**, choose **Review** for failing or unknown checks, **Paused** for snoozed or paused checks, or **Hosts** to jump directly to fleet readings. Inspect per-host **CPU / RAM / Disk** gauges and top processes, add checks via the **+ Add** bottom sheet, or tap **Pause** to pause indefinitely or snooze for `15m`, `1h`, or `4h` via `pi-durable`. Review any proposed action and approve or deny within 45 seconds. Replies carry the revision and approval ID from when you started speaking. If another screen changed the incident, review the new state before replying again.

Tap the fleet summary at the start of Chat to open Monitors. Suggested questions fill the message field for editing. While reading older messages, tap **Latest** or **New messages** to return to the end. Use **Copy** on a reply or select part of it. In Activity, tap the search icon to filter the current log by text or decision tier.

### Audio and voice

- **Listen** plays a short summary from the controller. Detailed diagnostics stay in the transcript. Replaying an expired or replaced approval tells you it is closed. Tap **Stop** on that reply or in the playback bar to cancel loading or stop playback. The bar shows elapsed and total time and remains available when you change tabs.
- **Mute spoken replies** in the header remembers your setting. Listen works once without unmuting future replies. Typed fleet questions stay quiet by default. Choose **Briefing** above the composer and select English, Hinglish, Hindi (`hi-IN`), Marathi (`mr-IN`), or Tamil (`ta-IN`) to get a summary. Calls, voice replies and briefings can play automatically.
- **Hands-free** starts continuous listening in the foreground. After a short silence the app sends the utterance. Wait for approval prompts to finish before saying “confirm” or “cancel”. Ordinary spoken responses can be interrupted. Use the switch again to stop listening.
- If permission is denied, tap **Open microphone settings** and allow the microphone under Permissions. Voice also requires Sarvam on the controller.
- Check the installed version on the connection screen or at the top of **Activity**.

Open **Activity** to see the recovery policy, Prism safety probability bars, `pi-durable` sidecar status, the latest **Detective** investigation brief and active countdown timers, and timestamped audit history. Probability bars appear only for scores returned by the controller. A local rule can block a request even when Prism assigns a low block probability.

Without a server-side Sarvam key, use typed replies and buttons. Audio uses the controller's transcription and speech endpoints and may consume credits. **Session options → Disconnect** asks before disconnecting this phone. **End call** changes the shared call state.

## Background alerts

Tap the **Off** bell in the header or **Enable** in Activity. Grant notification permission if prompted. Wait for the bell to show **On**. Incoming incidents use a high-importance call-style notification with `VISIBILITY_PRIVATE` (providing a redacted `"Incident alert · Unlock to view"` public version on locked screens, subject to the user's Android lock-screen notification visibility settings), checking `canUseFullScreenIntent()` on Android 14+ with a heads-up fallback, and re-alerting on missed-call `pi-durable` reminders. While the shared call is ringing, `MainActivity` requests `setShowWhenLocked` and `setTurnScreenOn` so the alert can appear over the lock screen. Unlock to **Answer** or **Decline**. Nightshift validates the stable `incident_id` and ringing phase before sending either action so heartbeats during unlock never expire a valid tap. A decline pauses the shared call. Repair approvals remain inside the app. Microphone capture still requires an explicit tap.

The ongoing notification reports connection status. Select **Stop alerts** there, tap **Stop** under Activity, or **Disconnect** from the room to end monitoring on this phone. If the connection drops, the service preserves the last known alert until the controller reports it cleared, and retries the WebSocket with exponential backoff of 1, 2, 4, 8, 16 and then 30 seconds. It applies the latest snapshot on reconnect. If WebSocket upgrades are rejected repeatedly, the service falls back to polling the snapshot every 30 seconds so alerts can still appear and clear. An incident that both starts and resolves entirely during an outage can still be missed.

This build is `1.2.0` (version code `6`). For an on-device demo on a OnePlus 12, set the **Alert Slider** to Ring, set Nightshift battery usage to **Unrestricted**, allow **Full-screen notifications**, and enable automatic NTP clock sync so alert timestamps and expiry match the controller.

The private demo uses a user-started [special-use foreground service](https://developer.android.com/develop/background-work/services/fgs/service-types) and an authenticated WebSocket at `/api/live` in monitor mode. Allow WebSocket upgrades through your HTTPS proxy. This needs no Firebase project. A process kill or reboot ends the session. Battery restrictions, Doze, notification settings and Do Not Disturb can delay or silence delivery. Full-screen call alerts depend on Android permissions and notification settings. Audio uses individual voice messages over HTTPS.

## Browser alternative

Start with Chrome on your Android phone. Keep the tab open on the same private HTTPS origin as the laptop. Tap **Enable ringtone** once on the phone and answer incoming calls there. The answering device plays the brief. Both screens show the transcript and approval.

## Choose a channel by the job it must do

- **Hands-free mode** uses an AudioWorklet to detect speech and interrupt playback. After answering, tap **Hands-free** and grant microphone permission. Wait until the confirmation prompt finishes before replying. Switching away from the tab turns off listening.
- **A short voice message** works in a foreground web session. Tap the microphone, speak, then stop. Nightshift sends up to 20 seconds to Saaras with the configured server key. The first version supports a small set of operator phrases. Enable HTTPS for microphone access. Browser scheduling can change after a tab switch or screen lock, and [Chrome on Android may pause MediaRecorder events](https://developer.mozilla.org/en-US/docs/Web/API/MediaRecorder/dataavailable_event).
- **A wake-up call** should go to the normal phone dialer when [Sarvam telephony](https://docs.sarvam.ai/voice-agents/deploy/telephony) is available. Carrier behavior, Do Not Disturb and call filtering still matter. The phone needs no VPN for a normal telephone call. Cloud tools would need a separate, narrowly scoped authenticated callback or outbound relay to reach the controller.
- **A background incoming call** needs delivery when the foreground app is closed. Begin with a visible [high-priority FCM alert](https://firebase.google.com/docs/cloud-messaging/android/message-priority) containing only an opaque incident ID. Fetch the incident after authentication. For actual VoIP, evaluate [Core-Telecom](https://developer.android.com/reference/androidx/core/telecom/package-summary) and [CallStyle](https://developer.android.com/develop/ui/compose/notifications/call-style). Check notification, full-screen and microphone permissions on the target Android version. Start microphone capture only after acceptance. A push alone cannot guarantee a ring.
