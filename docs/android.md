# Android delivery

Start with Chrome on your Android phone. Keep the tab open on the same private HTTPS origin as the laptop. Tap **Enable ringtone** once on the phone, trigger a failure on the laptop, and answer on the phone. The answering device plays the brief. Both screens show the transcript and approval.

## Choose a channel by the job it must do

- **Hands-free mode** uses an AudioWorklet to detect speech and interrupt playback. After answering, tap **Hands-free** and grant microphone permission. Wait until the confirmation prompt finishes before replying. Switching away from the tab turns off listening.
- **A short voice message** works in a foreground web session. Tap the microphone, speak, then stop. Nightshift sends up to 20 seconds to Saaras with the configured server key. The first version supports a small set of operator phrases. Enable HTTPS for microphone access. Browser scheduling can change after a tab switch or screen lock, and [Chrome on Android may pause MediaRecorder events](https://developer.mozilla.org/en-US/docs/Web/API/MediaRecorder/dataavailable_event).
- **A wake-up call** should go to the normal phone dialer when [Sarvam telephony](https://docs.sarvam.ai/voice-agents/deploy/telephony) is available. Verify the workspace, number and an outbound test to your own device first. Carrier behavior, Do Not Disturb and call filtering still matter. The phone needs no VPN for a normal telephone call. Cloud tools would need a separate, narrowly scoped authenticated callback or outbound relay to reach the controller.
- **An app-owned incoming call** is a later Kotlin milestone if telephony is unavailable or we need in-app call history. Begin with a visible [high-priority FCM alert](https://firebase.google.com/docs/cloud-messaging/android/message-priority) containing only an opaque incident ID. Fetch the incident after authentication. For actual VoIP, evaluate [Core-Telecom](https://developer.android.com/reference/androidx/core/telecom/package-summary) and [CallStyle](https://developer.android.com/develop/ui/compose/notifications/call-style). Check notification, full-screen and microphone permissions on the target Android version. Start microphone capture only after acceptance. A push alone cannot guarantee a ring.

## Device acceptance checklist

- [ ] On Wi-Fi and mobile data, connect through Tailscale and verify HTTPS, audio, microphone permission denial, and typed fallback.
- [ ] Trigger Nginx from the laptop. Answer on the phone. Confirm only the intended device speaks and a second approval is rejected.
- [ ] Switch apps, lock the screen, reconnect and let an approval expire. Confirm no old voice clip can execute a new request.
- [ ] Separately test a real phone call with the screen locked, battery saver enabled and Do Not Disturb on and off. Record missed calls and time to ring.
