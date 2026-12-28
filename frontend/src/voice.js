import { useEffect, useRef, useState } from "react";

import { Turns, wave } from "./turns";

let playback,
  player,
  playerUnlocked = false,
  activeObjectUrl = null,
  speechAbort = null,
  speechLine = null,
  speechTimer,
  synthReadyAt = 0,
  synthSpeaking = false,
  playToken = 0,
  context,
  framesReady;

const speakingListeners = new Set();
const SILENT_WAV =
  "data:audio/wav;base64,UklGRigAAABXQVZFZm10IBIAAAABAAEARKwAAIhYAQACABAAAABkYXRhAgAAAAEA";

function speaking() {
  return Boolean(
    speechAbort ||
    playback ||
    synthSpeaking ||
    window.speechSynthesis?.speaking ||
    window.speechSynthesis?.pending,
  );
}

function speechState() {
  if (!speechLine || !(speechAbort || playback || synthSpeaking)) return null;
  return { id: speechLine.id, loading: Boolean(speechAbort) };
}

function notifySpeaking() {
  const active = speechState();
  if (!active) speechLine = null;
  for (const listener of speakingListeners) listener(active);
}

export function useSpeaking() {
  const [active, setActive] = useState(speechState);
  useEffect(() => {
    speakingListeners.add(setActive);
    setActive(speechState());
    const hidden = () => {
      if (document.hidden) silence();
    };
    document.addEventListener("visibilitychange", hidden);
    window.addEventListener("pagehide", silence);
    return () => {
      speakingListeners.delete(setActive);
      document.removeEventListener("visibilitychange", hidden);
      window.removeEventListener("pagehide", silence);
    };
  }, []);
  return active;
}

function revokeObjectUrl() {
  if (activeObjectUrl) {
    URL.revokeObjectURL(activeObjectUrl);
    activeObjectUrl = null;
  }
}

function releasePlayer() {
  if (player) {
    player.onended = null;
    player.onerror = null;
    player.pause();
  }
  playback = null;
  revokeObjectUrl();
  player?.removeAttribute("src");
}

export function silence() {
  playToken++;
  clearTimeout(speechTimer);
  speechAbort?.abort();
  speechAbort = null;
  if (synthSpeaking || window.speechSynthesis?.speaking)
    synthReadyAt = Date.now() + 50;
  synthSpeaking = false;
  window.speechSynthesis?.cancel();
  releasePlayer();
  notifySpeaking();
}

export function enableSound() {
  if (window.AudioContext) {
    try {
      if (!context || context.state === "closed") {
        context = new AudioContext();
        framesReady = undefined;
      }
      context.resume().catch(() => {});
    } catch {
      // Text and HTML audio can still work without a Web Audio context.
      context = undefined;
    }
  }
  if (typeof Audio === "undefined") return;
  if (!player) {
    player = new Audio();
    player.preload = "auto";
  }
  if (!playerUnlocked && !playback) {
    const token = playToken;
    player.muted = true;
    player.src = SILENT_WAV;
    const attempt = player.play();
    if (attempt?.then) {
      attempt
        .then(() => {
          if (token === playToken && !playback) {
            player.pause();
            player.currentTime = 0;
          }
          if (token === playToken) player.muted = false;
          playerUnlocked = true;
        })
        .catch(() => {
          if (token === playToken) player.muted = false;
        });
    } else {
      player.muted = false;
      playerUnlocked = true;
    }
  }
}

export function ring() {
  if (!context) return;
  for (const offset of [0, 0.19]) {
    const tone = context.createOscillator(),
      gain = context.createGain();
    const start = context.currentTime + offset;
    tone.frequency.value = offset ? 640 : 480;
    gain.gain.setValueAtTime(0.001, start);
    gain.gain.exponentialRampToValueAtTime(0.1, start + 0.02);
    gain.gain.exponentialRampToValueAtTime(0.001, start + 0.32);
    tone.connect(gain).connect(context.destination);
    tone.start(start);
    tone.stop(start + 0.35);
  }
}

export function speak(line, live, warn, onExpired, getPendingId) {
  silence();
  if (document.hidden) return;
  speechLine = line;
  const token = playToken;
  function current() {
    if (token !== playToken) return false;
    if (
      (line.approval_expires != null &&
        Date.now() >= line.approval_expires * 1000) ||
      (line.approval_id && line.approval_id !== getPendingId?.())
    ) {
      silence();
      warn("That approval is no longer active. Check the current request.");
      return false;
    }
    return true;
  }
  const fallback = () => {
    if (!current()) return;
    if (
      !window.speechSynthesis ||
      typeof SpeechSynthesisUtterance === "undefined" ||
      !line.spoken
    ) {
      notifySpeaking();
      return warn("Audio unavailable. Follow the transcript.");
    }
    const speech = new SpeechSynthesisUtterance(line.spoken);
    const synthLangs = {
      "en-IN": "en-IN",
      hinglish: "hi-IN",
      "hi-IN": "hi-IN",
      "mr-IN": "mr-IN",
      "ta-IN": "ta-IN",
    };
    speech.lang = synthLangs[line.lang] || "en-IN";
    const finish = () => {
      if (token !== playToken) return;
      clearTimeout(speechTimer);
      synthSpeaking = false;
      notifySpeaking();
    };
    speech.onend = finish;
    speech.onerror = (e) => {
      if (token !== playToken) return;
      finish();
      if (!["interrupted", "canceled"].includes(e.error))
        warn("Audio paused. Tap Listen.");
    };
    synthSpeaking = true;
    notifySpeaking();
    const start = () => {
      if (!current()) return;
      const limit = Math.max(4000, (line.spoken || "").length * 120);
      speechTimer = setTimeout(() => {
        if (token !== playToken) return;
        if (!window.speechSynthesis.speaking) finish();
        else speechTimer = setTimeout(silence, limit);
      }, limit);
      try {
        window.speechSynthesis.speak(speech);
      } catch {
        finish();
        warn("Audio unavailable. Follow the transcript.");
      }
    };
    const delay = synthReadyAt - Date.now();
    if (delay > 0) speechTimer = setTimeout(start, delay);
    else start();
  };
  if (!live) return fallback();
  const controller = new AbortController();
  speechAbort = controller;
  notifySpeaking();
  let timedOut = false;
  speechTimer = setTimeout(() => {
    timedOut = true;
    controller.abort();
  }, 12000);
  let fallbackStarted = false;
  const failed = (err) => {
    if (token !== playToken || fallbackStarted) return;
    fallbackStarted = true;
    clearTimeout(speechTimer);
    speechAbort = null;
    releasePlayer();
    if (!timedOut && err?.name === "AbortError") {
      notifySpeaking();
      return;
    }
    if (err?.name === "NotAllowedError") {
      notifySpeaking();
      warn("Playback blocked by browser. Tap Listen to retry.");
      return;
    }
    if (!current()) return;
    warn(
      timedOut
        ? "Speech timed out. Using device speech."
        : "Bulbul unavailable. Using device speech.",
    );
    fallback();
  };
  fetch("/api/speech/" + encodeURIComponent(line.id), {
    signal: controller.signal,
  })
    .then(async (response) => {
      if (token !== playToken) return;
      if (response.status === 401) {
        silence();
        onExpired?.();
        return;
      }
      if (response.status === 409 || response.status === 404) {
        silence();
        warn("That reply is no longer current. Check the latest message.");
        return;
      }
      if (!response.ok) throw Error("Speech request failed");
      const blob = await response.blob();
      if (!current()) return;
      if (timedOut) return failed();
      clearTimeout(speechTimer);
      speechAbort = null;
      if (!player) {
        player = new Audio();
        player.preload = "auto";
      }
      revokeObjectUrl();
      activeObjectUrl = URL.createObjectURL(blob);
      player.muted = false;
      player.src = activeObjectUrl;
      playback = player;
      player.onended = () => {
        if (token === playToken && playback === player) {
          releasePlayer();
          notifySpeaking();
        }
      };
      player.onerror = () => failed();
      notifySpeaking();
      if (!current()) return;
      await player.play();
      playerUnlocked = true;
    })
    .catch(failed);
}

const constraints = {
  audio: { echoCancellation: true, noiseSuppression: true, channelCount: 1 },
};

const RECORDER_MIME_TYPES = [
  "audio/webm;codecs=opus",
  "audio/webm",
  "audio/ogg;codecs=opus",
  "audio/ogg",
  "audio/mp4",
  "audio/wav",
];
const ALLOWED_AUDIO = new Set([
  "audio/webm",
  "audio/ogg",
  "audio/mp4",
  "audio/wav",
]);

export function useVoice(room, send, warn, online, busy, request, enabled) {
  const [state, setState] = useState("off");
  const [remaining, setRemaining] = useState(20);
  const session = useRef(null);
  const latest = useRef();
  const active = enabled && online;
  const key = JSON.stringify([
    room?.phase,
    room?.incident_id,
    room?.pending?.id,
  ]);
  latest.current = { room, send, busy, online, key };

  function stop() {
    const current = session.current;
    if (!current) return;
    session.current = null;
    current.abort.abort();
    clearTimeout(current.timer);
    clearInterval(current.countdown);
    if (current.recorder) {
      current.recorder.onstop = null;
      current.recorder.ondataavailable = null;
      if (current.recorder.state !== "inactive") {
        try {
          current.recorder.stop();
        } catch {
          // Recorder already stopped.
        }
      }
    }
    if (current.node) {
      current.node.port.onmessage = null;
      current.node.disconnect();
      current.source.disconnect();
    }
    if (current.audioContext) current.audioContext.onstatechange = null;
    current.stream?.getTracks().forEach((track) => track.stop());
    setRemaining(20);
    setState("off");
  }

  useEffect(() => {
    const hidden = () => {
      if (document.hidden) stop();
    };
    document.addEventListener("visibilitychange", hidden);
    window.addEventListener("pagehide", stop);
    return () => {
      document.removeEventListener("visibilitychange", hidden);
      window.removeEventListener("pagehide", stop);
      stop();
    };
  }, [active]);

  useEffect(() => {
    const current = session.current;
    if (
      !current ||
      current.automatic ||
      !active ||
      current.stage === "dispatching"
    )
      return;
    stop();
    warn("Incident changed. Recording cancelled.");
  }, [key]);

  useEffect(() => {
    const current = session.current;
    if (!current || !current.automatic || !current.turns) return;
    current.turns.reset();
    current.ignoreUntil = performance.now() + 300;
    if (current.stage === "capturing") setState("listening");
  }, [key]);

  async function submit(current, body) {
    if (
      body.size === 0 ||
      !ALLOWED_AUDIO.has(body.type.split(";")[0].trim().toLowerCase())
    ) {
      stop();
      return warn(
        body.size === 0
          ? "Clip too short. Hold and speak briefly."
          : "Unsupported recording format. Use another browser or type a reply.",
      );
    }
    current.stage = "transcribing";
    const origin = latest.current.key;
    setState("transcribing");
    try {
      const { text } = await request(
        "/api/transcribe",
        { method: "POST", body },
        current.abort,
      );
      if (session.current !== current) return;
      if (
        latest.current.key !== origin ||
        latest.current.busy ||
        !latest.current.online
      )
        return warn("Incident changed. Please repeat your request.");
      if (!text) return warn("No speech detected. Try again.");
      current.stage = "dispatching";
      setState("dispatching");
      await latest.current.send("say", text);
    } catch (err) {
      if (session.current === current) {
        stop();
        warn(
          err?.message && err.message !== "Request failed. Please try again."
            ? err.message
            : "Could not transcribe. Try a shorter clip or type.",
        );
      }
    } finally {
      if (session.current === current) {
        current.stage = "capturing";
        if (current.automatic) setState("listening");
        else stop();
      }
    }
  }

  function listen(current) {
    const source = context.createMediaStreamSource(current.stream);
    const node = new AudioWorkletNode(context, "nightshift-frames");
    const turns = new Turns(context.sampleRate);
    Object.assign(current, { source, node, turns, ignoreUntil: 0 });
    node.port.onmessage = ({ data }) => {
      if (session.current !== current || current.stage !== "capturing") return;
      const { room, busy, online } = latest.current;
      const playing = speaking();
      // Never let an approval prompt, replay or its echo confirm a change.
      if (room.pending && playing)
        current.ignoreUntil = performance.now() + 350;
      if (
        busy ||
        !online ||
        room.phase !== "active" ||
        performance.now() < current.ignoreUntil
      ) {
        if (turns.started) setState("listening");
        turns.reset();
        return;
      }
      const result = turns.push(data, playing);
      if (result === "start") {
        silence();
        setState("speaking");
      } else if (result === "too-long") {
        stop();
        warn("Voice message too long. Please try a shorter request.");
      } else if (result) {
        submit(current, wave(result, context.sampleRate));
      }
    };
    source.connect(node).connect(context.destination);
    setState("listening");
  }

  async function start(automatic) {
    if (session.current || !active || busy) return;
    if (!room.live)
      return warn(
        "Add a Sarvam key for voice messages. Text and quick replies work now.",
      );
    if (!navigator.mediaDevices?.getUserMedia)
      return warn("Use HTTPS or localhost for microphone access.");
    if (!automatic && typeof MediaRecorder === "undefined")
      return warn(
        "Voice recording is unavailable in this browser. Type a reply instead.",
      );
    warn("");
    enableSound();
    if (!automatic) silence();
    const current = {
      automatic,
      abort: new AbortController(),
      stage: "capturing",
    };
    session.current = current;
    setState("starting");
    try {
      const stream = await navigator.mediaDevices.getUserMedia(constraints);
      if (session.current !== current) {
        stream.getTracks().forEach((t) => t.stop());
        return;
      }
      current.stream = stream;
      stream.getAudioTracks()[0].onended = () => {
        if (session.current === current) stop();
      };
      if (automatic) {
        if (!context?.audioWorklet || typeof AudioWorkletNode === "undefined") {
          stop();
          warn("Hands-free voice requires AudioWorklet support.");
          return;
        }
        current.audioContext = context;
        context.onstatechange = () => {
          if (
            session.current === current &&
            current.audioContext.state !== "running"
          ) {
            stop();
            warn("Hands-free audio interrupted. Tap Hands-free to restart.");
          }
        };
        await context.resume();
        if (session.current !== current) return;
        if (context.state !== "running") {
          stop();
          return warn("Audio is suspended. Tap Hands-free to retry.");
        }
        try {
          framesReady ??= context.audioWorklet.addModule("/frames.js");
          await framesReady;
          if (session.current === current) listen(current);
        } catch {
          framesReady = undefined;
          if (session.current !== current) return;
          stop();
          warn(
            "Could not load the hands-free audio worklet. Use the mic or type a reply.",
          );
        }
        return;
      }
      const mimeType =
        typeof MediaRecorder.isTypeSupported === "function"
          ? RECORDER_MIME_TYPES.find((type) =>
              MediaRecorder.isTypeSupported(type),
            )
          : undefined;
      const recorder = mimeType
        ? new MediaRecorder(stream, { mimeType })
        : new MediaRecorder(stream);
      current.recorder = recorder;
      const chunks = [];
      recorder.ondataavailable = (e) => chunks.push(e.data);
      recorder.onstop = () => {
        clearTimeout(current.timer);
        clearInterval(current.countdown);
        stream.getTracks().forEach((t) => t.stop());
        if (session.current === current)
          submit(
            current,
            new Blob(chunks, {
              type: chunks[0]?.type || recorder.mimeType || mimeType || "",
            }),
          );
      };
      recorder.start();
      const deadline = Date.now() + 20000;
      setRemaining(20);
      current.countdown = setInterval(() => {
        setRemaining(Math.max(0, Math.ceil((deadline - Date.now()) / 1000)));
      }, 250);
      setState("recording");
      current.timer = setTimeout(() => {
        if (recorder.state === "recording") recorder.stop();
      }, 20000);
    } catch (err) {
      if (session.current !== current) return;
      stop();
      if (err?.name === "NotAllowedError")
        return warn(
          "Microphone access denied. Allow microphone access in your browser settings.",
        );
      if (err?.name === "NotFoundError")
        return warn(
          "No microphone found. Connect a microphone or type a reply.",
        );
      warn("Microphone unavailable. Check permissions or type a reply.");
    }
  }

  return {
    state,
    remaining,
    stop,
    automatic: Boolean(session.current?.automatic),
    recording: state === "recording" || state === "speaking",
    loading:
      state === "starting" ||
      state === "transcribing" ||
      state === "dispatching",
    toggle: () => {
      if (state === "recording") {
        if (session.current?.recorder?.state === "recording")
          session.current.recorder.stop();
      } else start(false);
    },
    handsFree: () => (session.current ? stop() : start(true)),
  };
}
