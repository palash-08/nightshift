import { useEffect, useRef, useState } from "react";

import { Turns, wave } from "./turns";

let playback, context, framesReady;

function speaking() {
  return Boolean(
    playback ||
    window.speechSynthesis?.speaking ||
    window.speechSynthesis?.pending,
  );
}
export function silence() {
  window.speechSynthesis?.cancel();
  if (playback) {
    playback.onerror = null;
    playback.pause();
    playback = null;
  }
}

export function enableSound() {
  if (window.AudioContext) {
    context ??= new AudioContext();
    context.resume().catch(() => {});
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

export function speak(line, live, warn) {
  silence();
  const fallback = () => {
    if (!window.speechSynthesis)
      return warn("Audio unavailable. Follow the transcript.");
    const speech = new SpeechSynthesisUtterance(line.text);
    speech.lang = "en-IN";
    speech.onerror = (e) => {
      if (!["interrupted", "canceled"].includes(e.error))
        warn("Audio paused. Tap replay.");
    };
    window.speechSynthesis.speak(speech);
  };
  if (!live) return fallback();
  const player = new Audio("/api/speech/" + line.id);
  playback = player;
  const failed = () => {
    if (playback !== player) return;
    playback = null;
    warn("Bulbul unavailable. Using device speech.");
    fallback();
  };
  player.onended = () => {
    if (playback === player) playback = null;
  };
  player.onerror = failed;
  player.play().catch(failed);
}

const constraints = {
  audio: { echoCancellation: true, noiseSuppression: true, channelCount: 1 },
};

export function useVoice(room, send, warn, online, busy) {
  const [state, setState] = useState("off");
  const session = useRef(null);
  const latest = useRef();
  latest.current = { room, send, busy, online };
  const active = room?.phase === "active" && online;

  function stop() {
    const current = session.current;
    if (!current) return;
    session.current = null;
    current.abort.abort();
    clearTimeout(current.timer);
    if (current.recorder) current.recorder.onstop = null;
    if (current.node) {
      current.node.port.onmessage = null;
      current.node.disconnect();
      current.source.disconnect();
    }
    current.stream?.getTracks().forEach((track) => track.stop());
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
    if (!current) return;
    if (!current.automatic || !current.turns) return stop();
    current.turns.reset();
    current.ignoreUntil = performance.now() + 300;
    if (!current.sending) setState("listening");
  }, [room?.revision]);

  async function submit(current, body) {
    current.sending = true;
    const { room: origin, send: dispatch } = latest.current;
    setState("processing");
    try {
      const res = await fetch("/api/transcribe", {
        method: "POST",
        body,
        signal: current.abort.signal,
      });
      if (!res.ok) throw Error();
      const { text } = await res.json();
      if (session.current !== current) return;
      if (
        latest.current.room.revision !== origin.revision ||
        latest.current.busy ||
        !latest.current.online
      )
        return warn("Incident changed. Please repeat your request.");
      if (text) await dispatch("say", text);
      else warn("No speech detected. Try again.");
    } catch {
      if (!current.abort.signal.aborted) {
        stop();
        warn("Could not transcribe. Try a shorter clip or type.");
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
        framesReady ??= context.audioWorklet.addModule("/frames.js");
        await framesReady;
        if (session.current === current) listen(current);
        return;
      }
      const recorder = new MediaRecorder(stream);
      current.recorder = recorder;
      const chunks = [];
      recorder.ondataavailable = (e) => chunks.push(e.data);
      recorder.onstop = () => {
        stream.getTracks().forEach((t) => t.stop());
        if (session.current === current)
          submit(current, new Blob(chunks, { type: recorder.mimeType }));
      };
      recorder.start();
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
    stop,
    automatic: Boolean(session.current?.automatic),
    recording: state === "recording" || state === "speaking",
    loading: state === "starting" || state === "processing",
    toggle: () => {
      if (state === "recording") {
        if (session.current.recorder.state === "recording")
          session.current.recorder.stop();
      } else start(false);
    },
    handsFree: () => (session.current ? stop() : start(true)),
  };
}
