# Android operator app

The Kotlin and Jetpack Compose app connects to the same room as the web console. It checks for changes every two seconds while open. Keep the app visible and the screen unlocked to hear incoming incidents. Background push, lock-screen calls and full-duplex VoIP are still pending.

## Build and connect

Use JDK 17, Android SDK Platform 35 and Build Tools 34.0.0. Open `android/` in Android Studio or point `ANDROID_HOME` at your SDK and run the following from the repository root.

```sh
cd android
./gradlew testDebugUnitTest assembleDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk` on Android 8.0 or later. The debug APK is for private testing.

1. Start the [sandbox](../README.md#quick-start) or [private monitor](real-hosts.md). Keep the controller on loopback and use a private HTTPS origin reachable from your phone, such as Tailscale Serve. For an emulator on the controller host, use `http://10.0.2.2:8000` with the sandbox. Change the port to match your server.
2. Enter the origin without an API path. Leave the password empty in the sandbox. For monitoring use the operator password. The app remembers only the address. Reconnect after activity recreation. The agent token and Sarvam key stay off the phone.
3. Trigger **Break Nginx** on either screen in sandbox mode. Answer on Android to hear the brief. Tap **Mic**, speak, then tap **Send voice** or **Discard**. The countdown shows when the clip will send automatically at 20 seconds. Switching away cancels unfinished recording and stops playback.
4. Try `check status`, then `restart nginx`. Read the proposed action and approve or deny within 45 seconds. Replies carry the revision and approval ID from when you started speaking. If another screen changed the incident, review the new state before replying again.

Expand **Safety** to see the recovery policy, the latest decision and its source, and the six most recent audit entries in local time. Probability bars appear only for scores returned by the controller. A local rule can block a request even when Prism assigns a low block probability.

Without a server-side Sarvam key, use typed replies and buttons. Audio uses the controller's transcription and speech endpoints and may consume credits. **Leave** disconnects this phone. **Hang up** changes the shared call state.

## Browser alternative

Start with Chrome on your Android phone. Keep the tab open on the same private HTTPS origin as the laptop. Tap **Enable ringtone** once on the phone, trigger a failure on the laptop, and answer on the phone. The answering device plays the brief. Both screens show the transcript and approval.

## Choose a channel by the job it must do

- **Hands-free mode** uses an AudioWorklet to detect speech and interrupt playback. After answering, tap **Hands-free** and grant microphone permission. Wait until the confirmation prompt finishes before replying. Switching away from the tab turns off listening.
- **A short voice message** works in a foreground web session. Tap the microphone, speak, then stop. Nightshift sends up to 20 seconds to Saaras with the configured server key. The first version supports a small set of operator phrases. Enable HTTPS for microphone access. Browser scheduling can change after a tab switch or screen lock, and [Chrome on Android may pause MediaRecorder events](https://developer.mozilla.org/en-US/docs/Web/API/MediaRecorder/dataavailable_event).
- **A wake-up call** should go to the normal phone dialer when [Sarvam telephony](https://docs.sarvam.ai/voice-agents/deploy/telephony) is available. Verify the workspace, number and an outbound test to your own device first. Carrier behavior, Do Not Disturb and call filtering still matter. The phone needs no VPN for a normal telephone call. Cloud tools would need a separate, narrowly scoped authenticated callback or outbound relay to reach the controller.
- **A background incoming call** needs delivery when the foreground app is closed. Begin with a visible [high-priority FCM alert](https://firebase.google.com/docs/cloud-messaging/android/message-priority) containing only an opaque incident ID. Fetch the incident after authentication. For actual VoIP, evaluate [Core-Telecom](https://developer.android.com/reference/androidx/core/telecom/package-summary) and [CallStyle](https://developer.android.com/develop/ui/compose/notifications/call-style). Check notification, full-screen and microphone permissions on the target Android version. Start microphone capture only after acceptance. A push alone cannot guarantee a ring.

## Device acceptance checklist

- [ ] On Wi-Fi and mobile data, connect through Tailscale and verify HTTPS, audio, microphone permission denial, and typed fallback.
- [ ] Trigger Nginx from the laptop. Answer on the phone. Confirm only the intended device speaks and a second approval is rejected.
- [ ] Switch apps, lock the screen, reconnect and let an approval expire. Confirm no old voice clip can execute a new request.
- [ ] Separately test a real phone call with the screen locked, battery saver enabled and Do Not Disturb on and off. Record missed calls and time to ring.
