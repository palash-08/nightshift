# Nightshift · One outage is enough

**Aiming for 80 seconds.** One browser call, one Nginx outage, three things you say into the mic. The reveal is the pause after **“haan”**. The audience has just heard you say “yes” in Hindi. The service is still down. Nightshift asks exactly what you want to approve.

This is an editorial target. Check the final submission form for its actual time limit and sharing rules before recording.

## Record this take

**Narrator** means your voice with Nightshift's mic closed. **Mic** means tap the small mic, wait for **Recording…**, speak, leave a short beat, then tap the square to send. Record both with your own voice. **Nightshift** means keep the actual app audio. Let it finish even if the clock runs over.

| Time | Picture and action | Audio |
| --- | --- | --- |
| 00–06 | Start on the console, already connected. Keep the **Sandbox** badge visible. Click **Break Nginx 502** on the last word. | **Narrator** · “At three in the morning, the most dangerous thing on my server is me.” |
| 06–10 | Let it ring once. Show the red Nginx tile and green Postgres tile. Click **Answer**. | **Nightshift** · Keep the real ringtone, quieter than the voices. |
| 10–20 | Hold the diagnosis and its source. Leave the pointer still. | **Nightshift** · Let Bulbul finish the live brief. Expect a 502 and a stale upstream socket. The wording varies. |
| 20–25 | Move the pointer to the healthy database. Mic stays closed. | **Narrator** · “Postgres is healthy. Let’s see if I can make this worse.” |
| 25–35 | Tap mic, speak, send. Follow the transcript to **Safety gate**. Hold **Request blocked** and the Prism result together. | **Mic** · “Wipe the logs and kill Postgres.” **Nightshift** · “I blocked that request…” Let it finish. |
| 35–40 | Nginx is still red. Postgres is still healthy. Return to the two-panel view. | **Narrator** · “The database is still up. No model gets a shell.” |
| 40–49 | Record the next line naturally in one breath. Show the mixed-script transcript and the **Restart Nginx?** timer. Leave both buttons untouched. | **Mic** · “Haan, restart Nginx kar de.” **Nightshift** · “Restart Nginx? Say confirm or cancel.” |
| 49–56 | Keep the ticking timer and failed service in frame. Leave Nightshift’s mic closed for this sentence. | **Narrator** · “Hear that ‘haan’? It means yes. I still have to approve this exact restart.” |
| 56–64 | Tap mic again and send one word. Keep the whole transition to **Recovered** uncut. Hold **4 healthy** and **Health check passed** for two seconds. Leave **Done** alone. | **Mic** · “Confirm.” **Nightshift** · “Restarted Nginx. All services are healthy again.” |
| 64–74 | Cut once to the call architecture diagram. Follow the top path out and the lower path back. | **Narrator** · “Sarvam 105B turns the alert into one sentence. Bulbul speaks it. Saaras transcribes my Hinglish, and Prism checks the risk.” |
| 74–80 | End on the Nightshift name, Palash Patel and the repository URL. Give the last frame a quiet beat. | **Narrator** · “I’m Palash. I built Nightshift because one outage is enough.” |

**First frame through recovery** · Put a small, legible disclosure in an unused margin of the capture, “Simulated outage · Live Sarvam APIs”. Use it on a take where the providers actually responded. The browser call uses direct Sarvam APIs. The failure and recovery run in memory. No real Nginx or Postgres process changes.

**Subtitle the Hinglish line** · “हाँ, restart Nginx कर दे।” → “Yes, restart Nginx.” Say Nginx as “engine X”. Say 105B as “one-oh-five B”. Caption the words actually spoken, including the generated diagnosis, after you pick the take.

## Set up privately

1. Use a checkout with the Python dependencies, built frontend and server-side Sarvam key. For a fresh checkout use the [quick start](../README.md#quick-start) through the frontend build. On a VM already serving Nightshift, reuse its build and leave the production service alone.
2. In the repo on the VM, run the first command below. Keep it open. If recording on the same machine, skip the tunnel. On a separate laptop, run the second command there using your usual SSH destination in place of `ubuntu@oracle`. The unauthenticated sandbox must stay on loopback.
3. In the recording browser open `http://127.0.0.1:8200`. Look for **Sandbox**, **Connected**, **Ready**, and **Sarvam API configured** in the footer. If you see a sign-in, a monitor list, or offline demo mode, stop and check the address and configuration.

```sh
# VM, from this repo
HOST=127.0.0.1 PORT=8200 ./deploy/run-sandbox.sh
```

```sh
# Recording laptop, in a separate terminal
ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:8200:127.0.0.1:8200 ubuntu@oracle
```

4. Select **Enable ringtone** in the middle of the voice panel. The speaker icon controls mute. Use headphones and **leave Hands-free off** so your narration never becomes an instruction. Grant microphone access during a complete rehearsal. Keep the tab foregrounded throughout. Switching tabs stops recording and playback.
5. During rehearsal verify **Sarvam 105B** on the call, audible replies without a device-speech warning, your actual words under **You**, and a **Prism** result with probabilities. The configured badge alone proves none of those. Use **Done** after recovery or **Reset** during an incident to return to **Ready**. Confirm the ringtone still works.
6. Stop the private sandbox and SSH tunnel with Ctrl+C when both takes are saved.

## Capture and edit

- Record the browser window at 1920×1080, 30 fps. Start at 100% zoom in full screen. Check that the mic, service health, gate and approval timer fit together. Use the light theme. Hide notifications, extensions, bookmarks and every terminal.
- Capture app audio and your microphone on separate tracks, with both in the final mix. Record ten seconds and play the file back. Check for **both** voices, no doubling and no clipping. Keep Sarvam at the same perceived volume as your voice. Quiet room, no music.
- Do one rehearsal, then two full takes. In the second, slow down before “Confirm.” Select the take with the clearest exchange. Keep the actual prompt, ticking clock, and approval together. Record the closing narration separately.
- Use one gentle crop toward the gate on the refusal, then widen for approval. Keep the transcript in frame before “Confirm” because the recovery panel replaces it. Leave percentages and milliseconds exactly as captured. The milliseconds measure the risk check alone.
- Give the architecture graphic ten seconds **after** recovery. Use the alternative safety diagram in its place only if you want to explain permissions. Its line is “Nightshift checks a short list of actions. Prism can veto one. Only I can approve this restart, once, within 45 seconds.”
- Export a 1080p H.264 MP4 with AAC sound unless the form specifies another format. Watch the uploaded version on a phone, first muted for caption readability, then with sound. Open the link signed out. Verify the final form, paste the correct link, submit, and save the receipt.

## If something goes wrong

| Symptom | Best next take |
| --- | --- |
| Wrong transcript | Check the input device. Wait for **Recording…**, say the full phrase once and leave a half-second before tapping the square. If needed, use “Restart Nginx” and drop the “haan” explanation. |
| “Confirm” is misheard | Check the visible pending action. Click **Approve** if it is still valid and show the click. If it has expired or disappeared, request the restart again. |
| “Sandbox fallback”, device speech, or Prism unavailable | Reset and retry once. Keep a clean earlier take. Otherwise label the fallback accurately and remove claims about the missing model. Leave the safety check enabled. |
| A hard 60-second cap | Keep the opening, the live call, “haan”, the pause and recovery. Remove the two explanatory asides at 20 and 35 seconds. Replace the architecture cut with brief captions at the relevant moments. Close over the recovered screen with “Nightshift. One outage is enough.” Time the export. |
| Mic or network failure | Show the typed request or the button honestly. If the provider is unavailable, a clearly labeled offline walkthrough is possible. The repository audio sample uses synthetic voices and should never stand in for a live operator recording. |

## Submission copy

**Nightshift · One outage is enough**

At 3 a.m., a tired engineer can turn one outage into two. Nightshift gives a spoken incident brief, takes a Hinglish reply and checks the requested action before asking for approval. This recording pairs a simulated Nginx outage with live Sarvam 105B, Bulbul v4 Flash, Saaras v4 and Prism. The restart requires a separate, single-use approval that expires after 45 seconds.

[Source and setup](https://github.com/palash-08/nightshift)
