import React, { useState, useEffect, useRef } from "react";
import { createRoot } from "react-dom/client";
import {
  Activity,
  Bot,
  Box,
  Boxes,
  Check,
  ChevronRight,
  CircleCheck,
  CloudLightning,
  Cpu,
  Database,
  Eye,
  Globe,
  HardDrive,
  Headphones,
  History,
  Mic,
  MicOff,
  MoonStar,
  Pause,
  Phone,
  PhoneOff,
  Play,
  Plug,
  Radar,
  Radio,
  RotateCcw,
  Send,
  Server,
  ShieldCheck,
  Square,
  Terminal,
  Trash2,
  Volume2,
  VolumeX,
  Wifi,
  WifiOff,
  X,
} from "lucide-react";
import "@fontsource-variable/inter";
import "@fontsource/ibm-plex-mono/400.css";
import "./style.css";
import { enableSound, ring, silence, speak, useVoice } from "./voice";

const scenarios = [
  ["nginx_502", CloudLightning, "Break Nginx", "502"],
  ["cpu_99", Cpu, "Spike CPU", "99%"],
  ["disk_100", HardDrive, "Fill disk", "100%"],
];
const icons = {
  nginx: Server,
  api: Box,
  postgres: Database,
  disk_cpu: Cpu,
  worker: Cpu,
};
const clock = (ms) =>
  new Date(ms).toLocaleTimeString("en-GB", { hour12: false });
const phaseNames = {
  standby: "On standby",
  ringing: "Incoming call",
  paused: "Call ended",
  recovered: "Service restored",
  active: "On call",
  verifying: "Verifying recovery",
  investigating: "Investigating",
};
const policyNames = {
  assisted: "Assisted",
  autonomous: "Autonomous",
  observe: "Observe",
};
const waitingForAgent = (monitor) =>
  Boolean(monitor) &&
  !monitor.online &&
  (monitor.detail === "Waiting for agent" ||
    (!monitor.detail && !monitor.failures && !monitor.successes));
const statusLabel = (service) =>
  service.status === "healthy"
    ? "Healthy"
    : service.status === "unknown"
      ? service.detail || "Unknown"
      : (service.detail || "Critical").split(";")[0];

// A fixed waveform frames the call indicator without implying microphone input.
const waveHeights = [
  3, 5, 3, 8, 5, 11, 7, 3, 6, 10, 14, 8, 5, 9, 17, 24, 13, 6, 10, 7, 3, 9, 16,
  8, 14, 28, 46, 32, 13, 7, 17, 11, 5, 8, 13, 21, 10, 7, 4, 8,
];
function Waveform() {
  return (
    <div className="waveform">
      {waveHeights.map((height, i) => (
        <i key={i} style={{ height }} />
      ))}
    </div>
  );
}

function Orb({ phase }) {
  return (
    <div className={"orb " + phase} aria-hidden="true">
      <Waveform />
      <div className="dial">
        <div className="signal">
          {phase === "recovered" ? (
            <Check size={42} />
          ) : (
            [8, 18, 32, 15, 45, 27, 13, 21, 8].map((h, i) => (
              <i
                key={i}
                style={{ height: h, animationDelay: -i * 0.17 + "s" }}
              />
            ))
          )}
        </div>
      </div>
      <Waveform />
    </div>
  );
}

function Health({ services, monitors, onMonitorAction, disabled }) {
  const list = services || [];
  const dynamicById = Object.fromEntries(
    (monitors || []).map((m) => [m.id, m]),
  );
  const healthy = list.filter((s) => s.status === "healthy").length;
  const critical = list.some((s) => s.status === "critical");
  const tone = !list.length
    ? ""
    : healthy === list.length
      ? "safe"
      : critical
        ? "block"
        : "confirm";
  const kindIcon = (s, meta) => {
    if (meta?.kind === "http") return Globe;
    if (meta?.kind === "tcp") return Plug;
    if (meta?.kind === "metric")
      return meta.target === "disk_percent" ? HardDrive : Cpu;
    if (meta?.kind === "systemd") return Server;
    return icons[s.id] || Server;
  };
  return (
    <section className="panel health">
      <div className="heading">
        <Activity />
        Service health{" "}
        <span className={"ml-auto tiny " + tone}>
          {list.length ? `${healthy}/${list.length} healthy` : "Waiting"}
        </span>
      </div>
      <div
        className={
          "services" + (onMonitorAction || list.length === 1 ? " single" : "")
        }
      >
        {list.map((s) => {
          const meta = dynamicById[s.id];
          const Icon = kindIcon(s, meta);
          return (
            <div
              key={s.id}
              className={"service " + s.status}
              title={
                meta
                  ? `${meta.kind}: ${meta.target} (${meta.interval}s)`
                  : s.detail
              }
            >
              <span className="service-icon">
                <Icon />
              </span>
              <div className="service-meta">
                <strong>{s.name}</strong>
                <small>
                  <b className="dot" />
                  {onMonitorAction && s.detail && !meta?.paused && (
                    <span className="sr-only">{s.status} · </span>
                  )}
                  {meta?.paused
                    ? "Paused"
                    : (onMonitorAction && s.detail) || statusLabel(s)}
                </small>
                {meta && (
                  <code className="target">
                    {[
                      meta.kind?.toUpperCase(),
                      meta.interval && `${meta.interval}s`,
                      meta.target !== s.name && meta.target,
                    ]
                      .filter(Boolean)
                      .join(" · ")}
                  </code>
                )}
              </div>
              {meta && onMonitorAction && (
                <div className="service-actions ml-auto">
                  <button
                    type="button"
                    className="icon-btn"
                    disabled={disabled}
                    aria-label={
                      meta.paused ? `Resume ${meta.name}` : `Pause ${meta.name}`
                    }
                    onClick={() =>
                      onMonitorAction(meta.id, meta.paused ? "resume" : "pause")
                    }
                  >
                    {meta.paused ? <Play /> : <Pause />}
                  </button>
                  <button
                    type="button"
                    className="icon-btn remove"
                    disabled={disabled}
                    aria-label={`Remove ${meta.name}`}
                    onClick={() => onMonitorAction(meta.id, "remove")}
                  >
                    <Trash2 />
                  </button>
                </div>
              )}
            </div>
          );
        })}
      </div>
    </section>
  );
}

function MonitorPromptBar({ onPrompt, disabled, reply }) {
  const [prompt, setPrompt] = useState("");
  async function submit(e) {
    e.preventDefault();
    const text = prompt.trim();
    if (!text) return;
    const ok = await onPrompt(text);
    if (ok) setPrompt("");
  }
  return (
    <section className="panel monitor-prompt">
      <form onSubmit={submit}>
        <Bot />
        <input
          disabled={disabled}
          value={prompt}
          onChange={(e) => setPrompt(e.target.value)}
          maxLength={400}
          aria-label="Ask Nightshift to watch, list, pause, or remove a check"
          placeholder="Watch disk 90%…"
          title="Try watch port 5432, list monitors, pause nginx, or remove nginx"
        />
        <button className="send" disabled={disabled || !prompt.trim()}>
          <Send />
          Apply
        </button>
      </form>
      {reply && (
        <p className="muted prompt-reply" role="status">
          {reply}
        </p>
      )}
    </section>
  );
}

function MonitorBar({ monitor }) {
  const waiting = waitingForAgent(monitor);
  const PolicyIcon =
    monitor.policy === "observe"
      ? Eye
      : monitor.policy === "autonomous"
        ? Bot
        : ShieldCheck;
  return (
    <div className="sim monitor">
      <div>
        <h1>Live monitor</h1>
        <p className="muted">
          {waiting
            ? "Waiting for agent"
            : monitor.detail || "Watching the worker."}
        </p>
      </div>
      <div className="monitor-stats">
        <span className={"chip policy " + monitor.policy}>
          <PolicyIcon />
          {policyNames[monitor.policy] || monitor.policy}
        </span>
        <span
          className={
            "chip " + (waiting ? "confirm" : monitor.online ? "safe" : "block")
          }
        >
          {monitor.online ? <Wifi /> : <WifiOff />}
          {waiting
            ? "Waiting for agent"
            : monitor.online
              ? "Agent online"
              : "Agent offline"}
        </span>
        <span className="chip">
          <Radar />
          {monitor.managed ? "Managed worker" : "Read-only probe"}
        </span>
        <span className="chip">
          <code>
            {monitor.successes} ok · {monitor.failures} fail
          </code>
        </span>
        <span className={"chip " + (monitor.attempted ? "confirm" : "")}>
          {monitor.attempted ? "Restart attempted" : "No restart yet"}
        </span>
      </div>
    </div>
  );
}

function Gate({ room, send, disabled, now }) {
  const { decision: d, pending: p } = room;
  return (
    <section className="panel gate">
      <div className="heading">
        <ShieldCheck />
        Safety gate{" "}
        <span className={"ml-auto tiny " + (d?.tier || "")}>
          {d?.source || (room.live ? "Prism enabled" : "Local rules")}
        </span>
      </div>
      <div className="bars">
        {["safe", "confirm", "block"].map((k) => {
          const percent = d?.probabilities
            ? Math.round(d.probabilities[k] * 100)
            : null;
          return (
            <div key={k} className={k}>
              <div className="flex justify-between items-center">
                <span className="capitalize">{k}</span>
                <code>
                  {percent != null
                    ? percent + "%"
                    : d?.tier === k
                      ? "Match"
                      : "—"}
                </code>
              </div>
              <div className="track">
                <div
                  style={{
                    width: (percent ?? (d?.tier === k ? 100 : 0)) + "%",
                  }}
                />
              </div>
            </div>
          );
        })}
      </div>
      {p ? (
        <div className="approval">
          <div>
            <strong>{p.label}?</strong>{" "}
            <code>{Math.max(0, Math.ceil(p.expires - now / 1000))}s</code>
          </div>
          <button disabled={disabled} onClick={() => send("deny")}>
            <X />
            Deny
          </button>
          <button
            disabled={disabled}
            className="primary"
            onClick={() => send("approve")}
          >
            <Check />
            Approve
          </button>
        </div>
      ) : (
        <p className="muted note">
          {!d
            ? "Waiting for a request"
            : d.tier === "block"
              ? "Request blocked · No changes made"
              : d.tier === "safe"
                ? "Read-only inspection completed"
                : room.phase === "recovered"
                  ? "Approved · Recovery verified"
                  : "No approval pending"}
        </p>
      )}
    </section>
  );
}

function Audit({ audit }) {
  return (
    <section className="panel audit">
      <div className="heading">
        <History />
        Activity log{" "}
        <code className="ml-auto muted">
          {String(audit.length).padStart(2, "0")}
        </code>
      </div>
      <div className="entries">
        {audit.length ? (
          audit.map((entry, i) => (
            <div key={i} className="entry">
              <code>{clock(entry.at)}</code>
              <b className={"dot " + entry.tier} />
              <span>{entry.message}</span>
            </div>
          ))
        ) : (
          <div className="empty">
            <Terminal />
            No incidents yet
          </div>
        )}
      </div>
    </section>
  );
}

function App() {
  const [room, setRoom] = useState(null),
    [online, setOnline] = useState(false),
    [busy, setBusy] = useState(false);
  const [error, warn] = useState(""),
    [input, setInput] = useState(""),
    [muted, setMuted] = useState(false),
    [promptReply, setPromptReply] = useState("");
  const [now, setNow] = useState(Date.now()),
    [audio, setAudio] = useState(false);
  const end = useRef(null),
    lastPlayed = useRef(null),
    device = useRef(false);
  const phase = room?.phase,
    active = phase === "active";
  const latest = room?.transcript.at(-1);
  const monitor = room?.monitor;
  const liveMode = Boolean(monitor);
  const awaitingAgent = waitingForAgent(monitor);
  useEffect(() => {
    let socket,
      retry,
      alive = true;
    function connect() {
      socket = new WebSocket(
        (location.protocol === "https:" ? "wss://" : "ws://") +
          location.host +
          "/api/live",
      );
      socket.onmessage = (e) => {
        setRoom(JSON.parse(e.data));
        setOnline(true);
      };
      socket.onclose = () => {
        setOnline(false);
        if (alive) retry = setTimeout(connect, 1400);
      };
    }
    connect();
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => {
      alive = false;
      clearTimeout(retry);
      clearInterval(timer);
      socket.close();
      silence();
    };
  }, []);
  useEffect(() => {
    if (phase !== "ringing" || muted || !audio) return;
    ring();
    const timer = setInterval(ring, 2200);
    return () => clearInterval(timer);
  }, [phase, muted, audio]);
  useEffect(() => {
    if (!active && phase !== "recovered") {
      silence();
      if (phase !== "verifying") device.current = false;
      setInput("");
      return;
    }
    end.current?.scrollIntoView({ block: "nearest" });
    if (
      latest?.speaker === "Nightshift" &&
      device.current &&
      !muted &&
      latest.id !== lastPlayed.current
    ) {
      lastPlayed.current = latest.id;
      speak(latest, room.live, warn);
    }
  }, [latest?.id, phase, muted]);
  async function send(kind, value = "") {
    if (!online || busy) return;
    enableSound();
    setAudio(true);
    if (kind === "answer") device.current = true;
    warn("");
    setBusy(true);
    try {
      const res = await fetch("/api/events", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          kind,
          value,
          revision: room.revision,
          approval: room.pending?.id,
        }),
      });
      if (!res.ok)
        throw Error(
          res.status === 409
            ? "Incident changed. Check the latest update."
            : "Request failed. Try a shorter reply.",
        );
      setInput("");
    } catch (e) {
      warn(e.message);
    } finally {
      setBusy(false);
    }
  }
  async function sendMonitorPrompt(text) {
    if (!online || busy) return false;
    warn("");
    setBusy(true);
    try {
      const res = await fetch("/api/monitors/prompt", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ text, revision: room.revision }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok)
        throw Error(
          res.status === 409
            ? "State changed. Check the latest update."
            : data.detail || "Monitor request failed.",
        );
      setPromptReply(data.reply || "");
      if (data.snapshot) setRoom(data.snapshot);
      return true;
    } catch (e) {
      warn(e.message);
      return false;
    } finally {
      setBusy(false);
    }
  }
  async function monitorAction(id, action) {
    if (!online || busy) return;
    warn("");
    setBusy(true);
    try {
      const url =
        action === "remove"
          ? `/api/monitors/${encodeURIComponent(id)}?revision=${encodeURIComponent(room.revision)}`
          : `/api/monitors/${encodeURIComponent(id)}/${action}`;
      const res = await fetch(url, {
        method: action === "remove" ? "DELETE" : "POST",
        headers:
          action === "remove"
            ? undefined
            : { "Content-Type": "application/json" },
        body:
          action === "remove"
            ? undefined
            : JSON.stringify({ revision: room.revision }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok)
        throw Error(
          res.status === 409
            ? "State changed. Check the latest update."
            : data.detail || "Monitor action failed.",
        );
      setPromptReply(data.reply || "");
      if (data.snapshot) setRoom(data.snapshot);
    } catch (e) {
      warn(e.message);
    } finally {
      setBusy(false);
    }
  }
  const clip = useVoice(room, send, warn, online, busy);
  if (!room) return <div className="connecting">Connecting to Nightshift…</div>;
  const disabled = !online || busy || clip.loading || clip.recording;
  const completed = phase === "recovered",
    ringing = phase === "ringing";
  return (
    <div className="shell">
      <header>
        <div className="toolbar">
          <div className="brand">
            <MoonStar />
            Nightshift
          </div>
          <span className={"mode" + (liveMode ? " live" : "")}>
            {liveMode ? <Radio /> : <Boxes />}
            {liveMode ? "Live" : "Sandbox"}
          </span>
          <div className={"ml-auto connection " + (online ? "safe" : "block")}>
            <b className="dot" />
            {online ? "Connected" : "Reconnecting"}
          </div>
          {!liveMode && (
            <button
              className="reset"
              disabled={disabled || phase === "standby"}
              onClick={() => send("reset")}
            >
              <RotateCcw />
              Reset
            </button>
          )}
        </div>
      </header>
      <main>
        {liveMode ? (
          <>
            <MonitorBar monitor={monitor} />
            <MonitorPromptBar
              onPrompt={sendMonitorPrompt}
              disabled={disabled}
              reply={promptReply}
            />
          </>
        ) : (
          <div className="sim">
            <div>
              <h1>On-call console</h1>
              <p className="muted">Trigger an incident to test the response.</p>
            </div>
            <div className="scenarios">
              {scenarios.map(([key, Icon, name, value]) => (
                <button
                  key={key}
                  className={room.scenario === key ? "selected" : ""}
                  disabled={disabled || !!room.scenario}
                  onClick={() => send("trigger", key)}
                >
                  <Icon />
                  {name}
                  <code>{value}</code>
                </button>
              ))}
            </div>
          </div>
        )}
        <div className="gridwrap">
          <section className={"panel call " + phase}>
            <div className="heading">
              <Headphones />
              Voice channel
              <button
                className="sound ml-auto"
                aria-label={muted ? "Unmute speaker" : "Mute speaker"}
                onClick={() => {
                  enableSound();
                  setAudio(true);
                  silence();
                  setMuted(!muted);
                }}
              >
                {muted ? <VolumeX /> : <Volume2 />}
              </button>
            </div>
            <div className="hero">
              <Orb phase={phase} />
              <h2>
                {awaitingAgent && phase === "standby"
                  ? "Waiting for agent"
                  : busy && phase === "standby"
                    ? "Checking services…"
                    : phaseNames[phase] || "On standby"}
              </h2>
              <p>
                {
                  {
                    standby: awaitingAgent
                      ? monitor.detail ||
                        "Start the Nightshift agent to send the first health sample."
                      : liveMode
                        ? monitor.online
                          ? monitor.detail || "Worker is healthy"
                          : "Agent offline · last known worker state"
                        : "All systems healthy",
                    ringing:
                      "Nightshift · " +
                      (room.services.find((s) => s.status === "critical")
                        ?.name ||
                        room.services[0]?.name ||
                        "Worker") +
                      " alert",
                    paused: "Incident still open",
                    recovered: latest?.text,
                    active:
                      (room.triage || "Live diagnosis") +
                      " · " +
                      (room.live ? "Sarvam voice" : "Device speech"),
                    verifying:
                      "Waiting for three healthy samples" +
                      (monitor
                        ? " · " + Math.min(3, monitor.successes || 0) + "/3"
                        : ""),
                    investigating:
                      monitor?.detail || "Diagnosing the worker failure",
                  }[phase]
                }
              </p>
            </div>
            {active ? (
              <div className="conversation">
                <div className="transcript" aria-live="polite">
                  {room.transcript.map((line) => (
                    <div className="line" key={line.id}>
                      <strong>{line.speaker}</strong>
                      {line.text}
                      {line.speaker === "Nightshift" && (
                        <button
                          aria-label="Replay"
                          className="replay"
                          onClick={() => {
                            setMuted(false);
                            lastPlayed.current = line.id;
                            speak(line, room.live, warn);
                          }}
                        >
                          <Volume2 />
                        </button>
                      )}
                    </div>
                  ))}
                  <div ref={end} />
                </div>
                {room.live && (
                  <div className="voice-mode">
                    <button
                      type="button"
                      className={clip.automatic ? "listening" : ""}
                      aria-pressed={clip.automatic}
                      disabled={!clip.automatic && (disabled || !online)}
                      onClick={() => {
                        device.current = true;
                        clip.handsFree();
                      }}
                    >
                      {clip.automatic ? <MicOff /> : <Mic />}
                      {clip.automatic ? "Stop listening" : "Hands-free"}
                    </button>
                    <span role="status">
                      {
                        {
                          off: "Tap mic for one message",
                          starting: "Opening mic…",
                          recording: "Recording…",
                          speaking: "Hearing you…",
                          processing: "Processing…",
                          listening: room.pending
                            ? "Reply after the prompt"
                            : "Listening · speak to interrupt",
                        }[clip.state]
                      }
                    </span>
                  </div>
                )}
                {!room.pending && (
                  <div className="quick">
                    {["Check status", room.repair].filter(Boolean).map((t) => (
                      <button
                        key={t}
                        disabled={disabled}
                        onClick={() => send("say", t)}
                      >
                        {t}
                        <ChevronRight />
                      </button>
                    ))}
                  </div>
                )}
                <form
                  onSubmit={(e) => {
                    e.preventDefault();
                    if (input.trim()) send("say", input);
                  }}
                >
                  <button
                    type="button"
                    disabled={busy || clip.loading || !online || clip.automatic}
                    className={clip.recording ? "recording" : ""}
                    aria-label={
                      clip.recording
                        ? "Send voice message"
                        : "Record voice message"
                    }
                    onClick={clip.toggle}
                  >
                    {clip.recording ? <Square /> : <Mic />}
                  </button>
                  <input
                    aria-label="Call reply"
                    disabled={disabled}
                    value={input}
                    onChange={(e) => setInput(e.target.value)}
                    maxLength={400}
                    placeholder={
                      clip.state === "speaking"
                        ? "Pause to send…"
                        : clip.recording
                          ? "Recording · tap stop to send"
                          : clip.loading
                            ? "Processing voice…"
                            : room.pending
                              ? "Confirm or cancel…"
                              : liveMode
                                ? "Ask about the incident…"
                                : "Type a reply…"
                    }
                  />
                  <button
                    aria-label="Send"
                    className="send"
                    disabled={disabled || !input.trim()}
                  >
                    <Send />
                  </button>
                  <button
                    type="button"
                    className="end"
                    disabled={!online || busy}
                    aria-label="End call"
                    onClick={() => {
                      clip.stop();
                      silence();
                      send("hangup");
                    }}
                  >
                    <PhoneOff />
                  </button>
                </form>
              </div>
            ) : (
              <div className="actions">
                {ringing && (
                  <>
                    <button
                      disabled={disabled}
                      className="end"
                      onClick={() => send("hangup")}
                    >
                      <PhoneOff />
                      Decline
                    </button>
                    <button
                      disabled={disabled}
                      className="answer"
                      onClick={() => send("answer")}
                    >
                      <Phone />
                      Answer
                    </button>
                  </>
                )}
                {phase === "paused" && (
                  <button disabled={disabled} onClick={() => send("resume")}>
                    <Phone />
                    Call back
                  </button>
                )}
                {completed && (
                  <button disabled={disabled} onClick={() => send("reset")}>
                    <CircleCheck />
                    Done
                  </button>
                )}
                {phase === "standby" && (
                  <button
                    className="arm"
                    onClick={() => {
                      enableSound();
                      setAudio(true);
                      setMuted(false);
                      ring();
                    }}
                  >
                    <Volume2 />
                    {audio && !muted ? "Test ringtone" : "Enable ringtone"}
                  </button>
                )}
                {phase === "investigating" && (
                  <p className="muted wait-note">Diagnosing the worker…</p>
                )}
                {phase === "verifying" && (
                  <p className="muted wait-note">
                    Waiting for three healthy samples
                    {monitor
                      ? " · " + Math.min(3, monitor.successes || 0) + "/3"
                      : ""}
                  </p>
                )}
              </div>
            )}
          </section>
          <aside>
            <Health
              services={room.services}
              monitors={room.monitors}
              onMonitorAction={liveMode ? monitorAction : null}
              disabled={disabled}
            />
            <Gate room={room} send={send} disabled={disabled} now={now} />
            <Audit audit={room.audit} />
          </aside>
        </div>
        <footer>
          <span>
            Nightshift &nbsp; / &nbsp;{" "}
            {room.live
              ? "Sarvam API configured"
              : "Offline demo · Local rules and device speech"}
          </span>
          <span>
            {liveMode
              ? monitor.managed
                ? "Managed disposable worker"
                : "Live worker monitor"
              : "Simulated services only"}
          </span>
        </footer>
      </main>
      {error && (
        <button role="alert" className="error" onClick={() => warn("")}>
          {error}
          <X />
        </button>
      )}
    </div>
  );
}
createRoot(document.getElementById("root")).render(<App />);
