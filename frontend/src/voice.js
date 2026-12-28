import { useEffect, useRef, useState } from "react";

import { Turns, wave } from "./turns";

let playback,
  player,
  playerUnlocked = false,
  activeObjectUrl = null,
  speechAbort = null,
  speechLine = null,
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
    return () => speakingListeners.delete(setActive);
  }, []);
  return active;
}

function revokeObjectUrl() {
  if (activeObjectUrl) {
    URL.revokeObjectURL(activeObjectUrl);
    activeObjectUrl = null;
  }
}

export function silence() {
  playToken++;
  if (speechAbort) {
    speechAbort.abort();
    speechAbort = null;
  }
  synthSpeaking = false;
  window.speechSynthesis?.cancel();
  if (playback) {
    playback.onended = null;
    playback.onerror = null;
    playback.pause();
    playback = null;
  }
  revokeObjectUrl();
  notifySpeaking();
}

export function enableSound() {
  if (window.AudioContext) {
    context ??= new AudioContext();
    context.resume().catch(() => {});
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

export function speak(line, live, warn, onExpired) {
  silence();
  speechLine = line;
  const token = playToken;
  const fallback = () => {
    if (token !== playToken) return;
    if (line.approval_expires && Date.now() >= line.approval_expires * 1000) {
      notifySpeaking();
      return warn("This approval has expired. Check the current request.");
    }
    if (!window.speechSynthesis || !line.spoken) {
      notifySpeaking();
      return warn("Audio unavailable. Follow the transcript.");
    }
    const speech = new SpeechSynthesisUtterance(line.spoken);
    speech.lang = "en-IN";
    speech.onstart = () => {
      if (token === playToken) {
        synthSpeaking = true;
        notifySpeaking();
      }
    };
    speech.onend = () => {
      if (token === playToken) {
        synthSpeaking = false;
        notifySpeaking();
      }
    };
    speech.onerror = (e) => {
      if (token !== playToken) return;
      synthSpeaking = false;
      notifySpeaking();
      if (!["interrupted", "canceled"].includes(e.error))
        warn("Audio paused. Tap Listen.");
    };
    synthSpeaking = true;
    notifySpeaking();
    try {
      window.speechSynthesis.speak(speech);
    } catch {
      synthSpeaking = false;
      notifySpeaking();
      warn("Audio unavailable. Follow the transcript.");
    }
  };
  if (!live) return fallback();
  const controller = new AbortController();
  speechAbort = controller;
  notifySpeaking();
  let fallbackStarted = false;
  const failed = (err) => {
    if (token !== playToken || fallbackStarted) return;
    fallbackStarted = true;
    speechAbort = null;
    if (playback) {
      playback.onended = null;
      playback.onerror = null;
      playback.pause();
      playback = null;
    }
    revokeObjectUrl();
    if (err?.name === "NotAllowedError") {
      notifySpeaking();
      warn("Playback blocked by browser. Tap Listen to retry.");
      return;
    }
    warn("Bulbul unavailable. Using device speech.");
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
      if (token !== playToken) return;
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
          playback = null;
          revokeObjectUrl();
          notifySpeaking();
        }
      };
      player.onerror = () => failed();
      notifySpeaking();
      await player.play();
      playerUnlocked = true;
    })
    .catch((err) => {
      if (controller.signal.aborted || token !== playToken) return;
      speechAbort = null;
      failed(err);
    });
}

const constraints = {
  audio: { echoCancellation: true, noiseSuppression: true, channelCount: 1 },
};

const RECORDER_MIME_TYPES = [
  "audio/webm;codecs=opus",
  "audio/webm",
  "audio/ogg;codecs=opus",
  "audio/mp4",
];

export function useVoice(room, send, warn, online, busy, request, sessionKey) {
  const [state, setState] = useState("off");
  const [remaining, setRemaining] = useState(20);
  const session = useRef(null);
  const latest = useRef();
  latest.current = { room, send, busy, online };
  const active = room?.phase === "active" && online;
  const key = sessionKey ?? room?.revision;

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
    if (!current || current.automatic || !active) return;
    stop();
    warn("Incident changed. Recording cancelled.");
  }, [key]);

  useEffect(() => {
    const current = session.current;
    if (!current || !current.automatic || !current.turns) return;
    current.turns.reset();
    current.ignoreUntil = performance.now() + 300;
    if (!current.sending) setState("listening");
  }, [room?.revision]);

  async function submit(current, body) {
    current.sending = true;
    const { room: origin, send: dispatch } = latest.current;
    setState("processing");
    try {
      const { text } = await request(
        "/api/transcribe",
        { method: "POST", body },
        current.abort,
      );
      if (session.current !== current) return;
      if (
        latest.current.room?.revision !== origin?.revision ||
        latest.current.busy ||
        !latest.current.online
      )
        return warn("Incident changed. Please repeat your request.");
      if (text) await dispatch("say", text);
      else warn("No speech detected. Try again.");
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
        current.sending = false;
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
      if (session.current !== current || current.sending) return;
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
    if (!navigator.mediaDevices)
      return warn("Use HTTPS or localhost for microphone access.");
    warn("");
    enableSound();
    if (!automatic) silence();
    const current = { automatic, abort: new AbortController() };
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
        if (!context?.audioWorklet) {
          stop();
          warn("Hands-free voice requires AudioWorklet support.");
          return;
        }
        await context.resume();
        if (session.current !== current) return;
        framesReady ??= context.audioWorklet
          .addModule("/frames.js")
          .catch((error) => {
            framesReady = undefined;
            throw error;
          });
        await framesReady;
        if (session.current === current) listen(current);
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
              type: recorder.mimeType || mimeType || "audio/webm",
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
    } catch {
      if (session.current !== current) return;
      stop();
      warn("Microphone unavailable. Check permissions or type a reply.");
    }
  }

  return {
    state,
    remaining,
    stop,
    automatic: Boolean(session.current?.automatic),
    recording: state === "recording" || state === "speaking",
    loading: state === "starting" || state === "processing",
    toggle: () => {
      if (state === "recording") {
        if (session.current?.recorder?.state === "recording")
          session.current.recorder.stop();
      } else start(false);
    },
    handsFree: () => (session.current ? stop() : start(true)),
  };
}
