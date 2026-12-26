import { useEffect, useRef, useState } from "react";

let playback, context;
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
  player.onerror = failed;
  player.play().catch(failed);
}

export function useClip(room, send, warn) {
  const [recording, setRecording] = useState(false);
  const [loading, setLoading] = useState(false);
  const active = useRef(null);
  const revision = useRef();
  revision.current = room?.revision;
  useEffect(
    () => () => {
      if (active.current) {
        active.current.onstop = null;
        active.current.stream.getTracks().forEach((t) => t.stop());
        active.current = null;
        setRecording(false);
      }
    },
    [room?.revision],
  );
  async function toggle() {
    if (active.current) return active.current.stop();
    if (!room.live)
      return warn(
        "Add a Sarvam key for voice messages. Text and quick replies work now.",
      );
    if (!navigator.mediaDevices || !window.MediaRecorder)
      return warn("Use HTTPS or localhost for microphone access.");
    silence();
    setLoading(true);
    let stream;
    try {
      stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      if (revision.current !== room.revision) {
        stream.getTracks().forEach((t) => t.stop());
        return;
      }
      const recorder = new MediaRecorder(stream);
      const chunks = [];
      recorder.ondataavailable = (e) => chunks.push(e.data);
      recorder.onstop = async () => {
        stream.getTracks().forEach((t) => t.stop());
        active.current = null;
        setRecording(false);
        setLoading(true);
        try {
          const body = new Blob(chunks, { type: recorder.mimeType });
          const res = await fetch("/api/transcribe", { method: "POST", body });
          if (!res.ok) throw Error();
          const { text } = await res.json();
          if (revision.current !== room.revision)
            return warn("Incident changed. Please record again.");
          if (text) await send("say", text);
          else warn("No speech detected. Try again.");
        } catch {
          warn("Could not transcribe. Try a shorter clip or type.");
        } finally {
          setLoading(false);
        }
      };
      recorder.start();
      active.current = recorder;
      setRecording(true);
      setTimeout(() => {
        if (recorder.state === "recording") recorder.stop();
      }, 20000);
    } catch {
      stream?.getTracks().forEach((t) => t.stop());
      warn("Microphone unavailable. Check permissions or type a reply.");
    } finally {
      setLoading(false);
    }
  }
  return { recording, loading, toggle };
}
