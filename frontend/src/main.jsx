import React, { useState, useEffect, useRef } from "react";
import { createRoot } from "react-dom/client";
import {
  Activity,
  BellRing,
  Box,
  Boxes,
  Check,
  ChevronRight,
  CircleCheck,
  Clock,
  CloudLightning,
  Cpu,
  Database,
  Globe,
  HardDrive,
  Headphones,
  History,
  Mic,
  MicOff,
  Search,
  Plus,
  Pause,
  Phone,
  PhoneOff,
  Play,
  Plug,
  MessageCircle,
  Radio,
  RotateCcw,
  Send,
  Server,
  ShieldCheck,
  Square,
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
import {
  enableSound,
  ring,
  silence,
  speak,
  useSpeaking,
  useVoice,
} from "./voice";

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
function BrandMark() {
  return (
    <svg
      viewBox="0 0 32 32"
      fill="none"
      stroke="currentColor"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M26 22A13 13 0 0 1 12 4a13 13 0 1 0 14 18Z" />
      <path d="M15 13h4l2-6 4 10 2-4h3" stroke="#67e8f9" />
    </svg>
  );
}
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

const serviceKey = (item) => `${item?.host_id || "default"}:${item?.id}`;
const NAME_RE = /^[a-zA-Z0-9][a-zA-Z0-9 _.:/()%-]{0,47}$/;
const UNIT_RE = /^[a-zA-Z0-9@_.-]{1,80}\.service$/;
const APPROVE_WORDS = new Set([
  "confirm",
  "approve",
  "yes",
  "ok",
  "okay",
  "haan",
  "ha",
  "हाँ",
  "कर दे",
]);
const DENY_WORDS = new Set([
  "cancel",
  "deny",
  "no",
  "stop",
  "nahi",
  "nahin",
  "नहीं",
]);
const TERMINAL_STATUSES = new Set([
  "terminal",
  "completed",
  "failed",
  "faulted",
  "cancelled",
  "aborted",
  "succeeded",
  "done",
  "orphaned",
]);
function normalizeReply(text) {
  return text
    .trim()
    .toLowerCase()
    .replace(/[^\p{L}\p{M}\p{N}\s]+/gu, " ")
    .replace(/\s+/g, " ")
    .trim();
}
function validateMonitorSpec(spec) {
  if (!spec.name) return "Enter a monitor name.";
  if (!NAME_RE.test(spec.name))
    return "Name must start with a letter or number (up to 48 safe characters).";
  if (!spec.target) return "Enter a target.";
  if (spec.kind === "http") {
    try {
      const parsed = new URL(spec.target);
      if (parsed.protocol !== "http:" && parsed.protocol !== "https:")
        return "URL must start with http:// or https://.";
      if (!parsed.hostname) return "URL must include a hostname.";
      if (parsed.username || parsed.password)
        return "Credentials are not allowed in monitor URLs.";
    } catch {
      return "Enter a valid http:// or https:// URL.";
    }
  } else if (spec.kind === "tcp") {
    if (/\s/.test(spec.target) || spec.target.includes("/"))
      return "TCP target must be host:port.";
    let host = "";
    let portText = "";
    if (spec.target.startsWith("[")) {
      const end = spec.target.indexOf("]");
      if (end === -1 || spec.target[end + 1] !== ":")
        return "IPv6 TCP target must be [host]:port.";
      host = spec.target.slice(1, end);
      portText = spec.target.slice(end + 2);
    } else {
      const parts = spec.target.split(":");
      if (parts.length !== 2) return "TCP target must be host:port.";
      [host, portText] = parts;
    }
    const port = Number(portText);
    if (!host || !/^\d+$/.test(portText) || port < 1 || port > 65535)
      return "TCP target must include a host and port (1–65535).";
  } else if (spec.kind === "systemd") {
    const normalized =
      !spec.target.endsWith(".service") && !spec.target.includes(".")
        ? `${spec.target}.service`
        : spec.target;
    if (!UNIT_RE.test(normalized))
      return "Systemd unit must be a valid .service name.";
    spec.target = normalized;
  } else if (spec.kind === "metric") {
    if (
      !Number.isFinite(spec.threshold) ||
      spec.threshold < 1 ||
      spec.threshold > 99
    )
      return "Threshold must be between 1 and 99%.";
  }
  return "";
}

function Health({
  services,
  monitors,
  onMonitorAction,
  disabled,
  activeId,
  activeHostId,
  canSnooze,
  durableOnline,
}) {
  const [pauseKey, setPauseKey] = useState(null);
  const list = services || [];
  const dynamicById = Object.fromEntries(
    (monitors || []).map((m) => [serviceKey(m), m]),
  );
  const activeKey = activeId
    ? serviceKey({ host_id: activeHostId, id: activeId })
    : null;
  const pauseMeta = pauseKey ? dynamicById[pauseKey] : null;
  const pauseService = pauseKey
    ? list.find((s) => serviceKey(s) === pauseKey)
    : null;
  useEffect(() => {
    if (
      pauseKey &&
      (pauseKey === activeKey || !pauseMeta || pauseMeta.paused)
    )
      setPauseKey(null);
  }, [pauseKey, activeKey, pauseMeta]);
  const enabled = list.filter((s) => !dynamicById[serviceKey(s)]?.paused);
  const healthy = enabled.filter((s) => s.status === "healthy").length;
  const tone = !enabled.length
    ? ""
    : healthy === enabled.length
      ? "safe"
      : enabled.some((s) => s.status === "critical")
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
        {onMonitorAction ? "Monitors" : "Service health"}
        <span className={"ml-auto tiny " + tone}>
          {!list.length
            ? "No monitors yet"
            : !enabled.length
              ? "All paused"
              : healthy === enabled.length
                ? `${healthy} healthy`
                : `${healthy}/${enabled.length} healthy`}
        </span>
      </div>
      <div
        className={
          "services" + (onMonitorAction || list.length === 1 ? " single" : "")
        }
      >
        {list.map((s) => {
          const rowKey = serviceKey(s);
          const meta = dynamicById[rowKey];
          const Icon = kindIcon(s, meta);
          const incident = Boolean(activeKey && rowKey === activeKey);
          const displayName = s.name || meta?.name || s.id;
          const hostPrefix =
            s.host_id &&
            s.host_id !== "default" &&
            !displayName.startsWith(`${s.host_id} · `)
              ? `${s.host_id} · `
              : "";
          const actionLabel = `${hostPrefix}${displayName}`;
          return (
            <div
              key={rowKey}
              className={"service " + (meta?.paused ? "paused" : s.status)}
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
                <strong>{displayName}</strong>
                {incident && (
                  <span className="tiny confirm"> Active incident</span>
                )}
                <small>
                  <b className="dot" aria-hidden="true" />
                  {onMonitorAction && s.detail && !meta?.paused && (
                    <span className="sr-only">{s.status} · </span>
                  )}
                  {meta?.paused
                    ? s.detail?.startsWith("Snoozed")
                      ? s.detail
                      : "Paused"
                    : (onMonitorAction && s.detail) || statusLabel(s)}
                </small>
                {meta && (
                  <code className="target">
                    {[
                      meta.kind?.toUpperCase(),
                      meta.interval && `${meta.interval}s`,
                      meta.target !== displayName && meta.target,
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
                    disabled={disabled || (incident && !meta.paused)}
                    aria-label={
                      meta.paused
                        ? `Resume ${actionLabel}`
                        : `Pause ${actionLabel}`
                    }
                    onClick={() =>
                      meta.paused
                        ? onMonitorAction(meta.id, "resume")
                        : setPauseKey(rowKey)
                    }
                  >
                    {meta.paused ? <Play /> : <Pause />}
                  </button>
                  <button
                    type="button"
                    className="icon-btn remove"
                    disabled={disabled || incident}
                    aria-label={`Remove ${actionLabel}`}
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
      {pauseKey && pauseKey !== activeKey && pauseMeta && !pauseMeta.paused && (
        <Sheet
          title={"Pause " + (pauseService?.name || pauseMeta.name)}
          close={() => setPauseKey(null)}
        >
          <div className="pause-options">
            {[
              ["Pause", 0],
              ["15m", 900],
              ["1h", 3600],
              ["4h", 14400],
            ].map(([label, seconds]) => (
              <button
                key={label}
                disabled={disabled || (seconds > 0 && !canSnooze)}
                onClick={() => {
                  const id = pauseMeta.id;
                  setPauseKey(null);
                  onMonitorAction(id, "pause", seconds);
                }}
              >
                {label}
              </button>
            ))}
          </div>
          {!canSnooze ? (
            <p className="tiny confirm note">
              Timed snoozes require durable workflows.
            </p>
          ) : !durableOnline ? (
            <p className="tiny confirm note">
              Sidecar offline. Timers may run late.
            </p>
          ) : null}
        </Sheet>
      )}
    </section>
  );
}

function metric(value, digits = 1, unit = "%") {
  return Number.isFinite(value) ? value.toFixed(digits) + unit : "—";
}
function MonitorOverview({ monitor, hosts }) {
  const waiting = waitingForAgent(monitor);
  return (
    <>
      <div className="overview">
        <div
          className={waiting ? "confirm" : monitor.online ? "safe" : "block"}
        >
          {monitor.online ? <Wifi /> : <WifiOff />}
          {waiting
            ? "Waiting for first heartbeat"
            : monitor.online
              ? "Agent connected"
              : "Agent disconnected"}
          <span className="muted">{policyNames[monitor.policy]}</span>
        </div>
        {monitor.managed && (
          <p>
            Managed worker ·{" "}
            {monitor.attempted ? "Restart attempted" : "No restart yet"}
          </p>
        )}
      </div>
      <div className="fleet">
        {hosts.map((stats, i) => {
          const available = stats.metrics_available !== false;
          const online = stats.online ?? monitor.online;
          const id = stats.id || "Host " + (i + 1);
          return (
            <section
              className={"panel" + (!online ? " offline-host" : "")}
              key={id}
            >
              <div className="heading">
                <Server />
                {id}
                <span
                  className={
                    "ml-auto connection " + (online ? "safe" : "block")
                  }
                >
                  <b className="dot" aria-hidden="true" />
                  {online ? "Online" : "Offline"}
                </span>
              </div>
              {!online && (
                <p className="note host-meta confirm">
                  {Number.isFinite(stats.last_seen_ms)
                    ? `Last seen ${clock(stats.last_seen_ms)}`
                    : "Offline"}
                  {available ? " · Last known" : ""}
                </p>
              )}
              {available && stats.cpu_pct == null ? (
                <p className="note muted">Waiting for metrics</p>
              ) : (
                <>
                  <div className="bars">
                    {[
                      ["CPU", stats.cpu_pct, "info"],
                      ["RAM", stats.mem_pct, "violet"],
                      ["Disk", stats.disk_pct, "safe"],
                    ].map(([label, raw, color]) => {
                      const value =
                        available && Number.isFinite(raw) ? raw : null;
                      return (
                        <div
                          key={label}
                          className={
                            value >= 90
                              ? "block"
                              : value >= 75
                                ? "confirm"
                                : color
                          }
                        >
                          <div className="flex justify-between items-center">
                            {label}
                            <code>{metric(value)}</code>
                          </div>
                          {value !== null && (
                            <div className="track">
                              <div style={{ width: value + "%" }} />
                            </div>
                          )}
                        </div>
                      );
                    })}
                  </div>
                  {available && (
                    <p className="muted note">
                      {Number.isFinite(stats.mem_gb) &&
                        Number.isFinite(stats.total_gb) && (
                          <>
                            RAM {metric(stats.mem_gb, 1, "")} /{" "}
                            {metric(stats.total_gb, 1, " GiB")}
                            {" · "}
                          </>
                        )}
                      Load average · 1m {metric(stats.load_1, 2, "")} · 5m{" "}
                      {metric(stats.load_5, 2, "")}
                    </p>
                  )}
                  {[
                    ["CPU", stats.top_cpu, "chip-cpu"],
                    ["RAM", stats.top_mem, "chip-mem"],
                  ].map(
                    ([label, list, chipClass]) =>
                      available &&
                      list?.length > 0 && (
                        <div className="processes" key={label}>
                          Top {label}
                          {list.slice(0, 3).map((p, index) => (
                            <code key={index} className={chipClass}>
                              {p.name}{" "}
                              {label === "CPU"
                                ? metric(p.cpu, 0)
                                : metric(p.mem_mb, 0, " MiB")}
                            </code>
                          ))}
                        </div>
                      ),
                  )}
                </>
              )}
            </section>
          );
        })}
      </div>
    </>
  );
}

function Sheet({ title, close, children }) {
  const ref = useRef(null);
  useEffect(() => {
    const dialog = ref.current;
    if (dialog && !dialog.open) dialog.showModal();
    return () => {
      if (dialog?.open) dialog.close();
    };
  }, []);
  return (
    <dialog
      ref={ref}
      aria-label={title}
      onCancel={close}
      onClick={(e) => {
        if (e.target === ref.current) close();
      }}
    >
      <div className="sheet">
        <div className="heading">
          {title}
          <button
            className="icon-btn ml-auto"
            aria-label="Close"
            onClick={close}
          >
            <X />
          </button>
        </div>
        {children}
      </div>
    </dialog>
  );
}

function AddMonitor({ close, disabled, submit, onError }) {
  const [kind, setKind] = useState("http");
  const [metric, setMetric] = useState("cpu_percent");
  const [error, setError] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const submittingRef = useRef(false);
  const mountedRef = useRef(true);
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);
  const disk = metric === "disk_percent";
  const targets = {
    http: ["URL", "https://example.com/health"],
    tcp: ["Host and port", "localhost:5432"],
    systemd: ["Service unit", "nginx.service"],
  };
  return (
    <Sheet title="Add monitor" close={close}>
      <form
        className="add-form"
        onSubmit={async (e) => {
          e.preventDefault();
          if (disabled || submittingRef.current) return;
          const spec = Object.fromEntries(new FormData(e.currentTarget));
          spec.name = String(spec.name ?? "").trim();
          spec.target = String(spec.target ?? "").trim();
          spec.interval = Number(spec.interval);
          if (kind === "metric") spec.threshold = Number(spec.threshold);
          const invalid = validateMonitorSpec(spec);
          if (invalid) {
            setError(invalid);
            return;
          }
          submittingRef.current = true;
          setSubmitting(true);
          setError("");
          try {
            const ok = await submit(spec);
            if (ok !== false && mountedRef.current) close();
          } catch (err) {
            if (mountedRef.current) setError(err.message);
            else onError?.(err.message);
          } finally {
            submittingRef.current = false;
            if (mountedRef.current) setSubmitting(false);
          }
        }}
      >
        <label>
          Name
          <input
            name="name"
            required
            maxLength={48}
            placeholder="Production API"
          />
        </label>
        <label>
          Check type
          <select
            name="kind"
            value={kind}
            onChange={(e) => {
              setKind(e.target.value);
              setError("");
            }}
          >
            {["http", "tcp", "metric", "systemd"].map((k) => (
              <option key={k} value={k}>
                {k === "metric"
                  ? "Host metric"
                  : k === "systemd"
                    ? k
                    : k.toUpperCase()}
              </option>
            ))}
          </select>
        </label>
        {kind === "metric" ? (
          <>
            <label>
              Metric
              <select
                name="target"
                value={metric}
                onChange={(e) => setMetric(e.target.value)}
              >
                <option value="cpu_percent">CPU</option>
                <option value="memory_percent">RAM</option>
                <option value="disk_percent">Disk</option>
              </select>
            </label>
            {disk && (
              <label>
                Mount
                <select name="mount">
                  {["/", "/home", "/var", "/tmp"].map((path) => (
                    <option key={path}>{path}</option>
                  ))}
                </select>
              </label>
            )}
            <label>
              Threshold (%)
              <input
                key={metric}
                required
                type="number"
                name="threshold"
                min="1"
                max="99"
                step="0.1"
                defaultValue={disk ? 90 : 85}
              />
            </label>
          </>
        ) : (
          <label key={kind}>
            {targets[kind][0]}
            <input
              required
              type={kind === "http" ? "url" : "text"}
              name="target"
              maxLength={256}
              placeholder={targets[kind][1]}
            />
          </label>
        )}
        <label>
          Interval
          <select name="interval" defaultValue="30">
            {[10, 30, 60].map((s) => (
              <option key={s} value={s}>
                {s}s
              </option>
            ))}
          </select>
        </label>
        {error && (
          <p role="alert" className="block">
            {error}
          </p>
        )}
        <button disabled={disabled || submitting} className="primary">
          Add monitor
        </button>
      </form>
    </Sheet>
  );
}

function Detective({ report, incidentId }) {
  if (!report) return null;
  const current = Boolean(incidentId && report.incident_id === incidentId);
  const confidence = Number.isFinite(report.confidence)
    ? Math.round(report.confidence * 100)
    : null;
  const timestamp = report.at;
  return (
    <section className="panel detective">
      <div className="heading">
        <Search />
        Detective brief{" "}
        <span className={"tiny " + (current ? "safe" : "muted")}>
          {current ? "Current" : "Previous incident"}
        </span>
        <code className="ml-auto muted">{timestamp && clock(timestamp)}</code>
      </div>
      <p>{report.brief}</p>
      {report.action && (
        <p>
          <strong>Suggested action</strong> ·{" "}
          {report.action.replaceAll("_", " ")}
        </p>
      )}
      <div className="flex justify-between">
        <span>{report.source}</span>
        <code>{metric(confidence, 0)} confidence</code>
      </div>
      <div className="track">
        <div style={{ width: (confidence ?? 0) + "%" }} />
      </div>
    </section>
  );
}

function Recovery({
  title,
  action = "Reload console",
  onClick = () => location.reload(),
}) {
  return (
    <div className="connecting">
      <section className="panel recovery" role="alert">
        <h2>{title}</h2>
        <button className="primary" onClick={onClick}>
          {action}
        </button>
      </section>
    </div>
  );
}
class ErrorBoundary extends React.Component {
  state = { failed: false };
  static getDerivedStateFromError() {
    return { failed: true };
  }
  render() {
    return this.state.failed ? (
      <Recovery title="Console unavailable" />
    ) : (
      this.props.children
    );
  }
}

function binding(room) {
  return JSON.stringify([
    room.incident_id || room.scenario,
    room.pending?.id || null,
  ]);
}

function Approval({ pending: p, send, disabled, now }) {
  if (!p) return null;
  const seconds = Number.isFinite(p.expires)
    ? Math.max(0, Math.ceil(p.expires - now / 1000))
    : 0;
  const urgent = seconds <= 10;
  const locked = disabled || !seconds || !p.id;
  return (
    <div className="approval" role="region" aria-label="Approval required">
      <div>
        <strong>{p.label}?</strong>{" "}
        <code className={urgent ? "block" : ""}>{seconds}s</code>
      </div>
      <button type="button" disabled={locked} onClick={() => send("deny")}>
        <X />
        Cancel
      </button>
      <button
        type="button"
        disabled={locked}
        className="approve"
        onClick={() => send("approve")}
      >
        <Check />
        Approve
      </button>
    </div>
  );
}

function Gate({ room }) {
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
      {d?.probabilities && (
        <div className="bars">
          {["safe", "confirm", "block"].map((k) => {
            const percent = Number.isFinite(d.probabilities[k])
              ? Math.round(d.probabilities[k] * 100)
              : null;
            return (
              <div key={k} className={k}>
                <div className="flex justify-between items-center">
                  <span className="capitalize">{k}</span>
                  <code>{metric(percent, 0)}</code>
                </div>
                <div className="track">
                  <div
                    style={{
                      width: (percent ?? 0) + "%",
                    }}
                  />
                </div>
              </div>
            );
          })}
        </div>
      )}
      <p className="muted note">
        {p
          ? "Awaiting approval"
          : !d
            ? "Waiting for a request"
            : d.tier === "block"
              ? "Request blocked"
              : d.tier === "safe"
                ? "Allowed"
                : room.phase === "recovered"
                  ? room.monitor && !room.monitor.attempted
                    ? "Recovery verified"
                    : "Approved · Recovery verified"
                  : "Approval required by policy"}
        {d?.action &&
          !(
            room.monitor &&
            !room.monitor.managed &&
            d.action === "restart_worker"
          ) &&
          " · " + d.action.replaceAll("_", " ")}
      </p>
    </section>
  );
}

function formatCountdown(ms) {
  const sec = Math.max(0, Math.ceil(ms / 1000));
  if (sec < 60) return `${sec}s`;
  const min = Math.floor(sec / 60);
  if (min < 60) return `${min}m ${sec % 60}s`;
  const hr = Math.floor(min / 60);
  return `${hr}h ${min % 60}m`;
}

function DurableWorkflows({ durable, now }) {
  if (!durable?.enabled && !durable?.online && !durable?.tasks?.length)
    return null;
  const tasks = (durable.tasks || []).filter(
    (t) => !TERMINAL_STATUSES.has(t.status),
  );
  const online = Boolean(durable.online);
  return (
    <section className="panel durable">
      <div className="heading">
        <Clock />
        Durable workflows
        <span className={"ml-auto tiny " + (online ? "safe" : "confirm")}>
          {online ? "Sidecar online" : "Sidecar offline"}
        </span>
      </div>
      {tasks.length ? (
        <div className="durable-list">
          {tasks.map((t) => {
            const [role, Icon, color] = /escalat/i.test(t.kind)
              ? ["Escalation", BellRing, "block"]
              : /snooze|unpause|resume/i.test(t.kind)
                ? ["Snooze", Clock, "info"]
                : /detective/i.test(t.kind)
                  ? ["Detective", Search, "violet"]
                  : ["Workflow", Clock, "muted"];
            const tone =
              t.status === "sleeping"
                ? "confirm"
                : t.status === "running"
                  ? "safe"
                  : t.status === "waiting" || t.status === "completing"
                    ? "info"
                    : "";
            return (
              <div key={t.id} className="durable-row">
                <span className={"role " + color}>
                  <Icon />
                  {role}
                </span>
                <div className="durable-meta">
                  <strong>{t.label}</strong>
                  <small className={tone}>
                    {t.status}
                    {Number.isFinite(t.wake_at)
                      ? t.wake_at <= now
                        ? online
                          ? " · Overdue"
                          : " · stale (sidecar offline)"
                        : ` · in ${formatCountdown(t.wake_at - now)}`
                      : ""}
                  </small>
                </div>
                <code className="tiny">#{t.id}</code>
              </div>
            );
          })}
        </div>
      ) : (
        <p className="muted note">No active timers.</p>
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
              <b className={"dot " + entry.tier} role="img" aria-label={entry.tier || "info"} />
              <span>{entry.message}</span>
            </div>
          ))
        ) : (
          <div className="empty">No activity yet</div>
        )}
      </div>
    </section>
  );
}

function App() {
  const [expired, setExpired] = useState(false);
  if (expired)
    return (
      <Recovery title="Authentication required" action="Reload / Sign in" />
    );
  return <Console onExpired={() => setExpired(true)} />;
}

function Console({ onExpired }) {
  const latestSeqRef = useRef(0);
  const serverEpochRef = useRef(null);
  const snapshotRef = useRef(null);
  const addSubmittingRef = useRef(false);
  const [failed, setFailed] = useState(false);
  const [degraded, setDegraded] = useState(false);
  const [originError, setOriginError] = useState("");
  const [attempt, setAttempt] = useState(0);
  const [notice, setNotice] = useState("");
  const speech = useSpeaking();

  function acceptSnapshot(next, resetSeq = false) {
    if (
      typeof next?.phase !== "string" ||
      !Array.isArray(next.services) ||
      !Array.isArray(next.transcript)
    )
      throw Error("Invalid console update.");
    const epoch = next.server_epoch ?? null;
    if (resetSeq || (epoch !== null && epoch !== serverEpochRef.current)) {
      latestSeqRef.current = 0;
    }
    if (epoch !== null) serverEpochRef.current = epoch;
    const seq = next.snapshot_seq;
    if (Number.isFinite(seq) && seq > 0) {
      if (seq < latestSeqRef.current) return false;
      latestSeqRef.current = seq;
    }
    const previous = snapshotRef.current;
    if (previous && binding(previous) !== binding(next)) {
      setDraft(null);
      if (
        previous.pending?.id &&
        next.pending?.id &&
        previous.pending.id !== next.pending.id
      )
        setNotice("Approval changed — review the new request before replying.");
    }
    snapshotRef.current = next;
    setRoom(next);
    return true;
  }

  async function request(url, options, controller = new AbortController()) {
    const slow = url === "/api/transcribe" || url === "/api/briefing";
    let timedOut = false;
    const timeout = setTimeout(() => {
      timedOut = true;
      controller.abort();
    }, slow ? 20000 : 12000);
    try {
      const response = await fetch(url, {
        ...options,
        signal: controller.signal,
      });
      if (response.status === 401) {
        onExpired();
        const err = Error("Authentication required");
        err.status = 401;
        throw err;
      }
      const data = await response.json().catch((err) => {
        if (response.ok || controller.signal.aborted) throw err;
        return {};
      });
      if (!response.ok || data.blocked || data.ok === false) {
        const detail = Array.isArray(data.detail)
          ? data.detail.map((d) => d.msg).join(" · ")
          : data.detail;
        if (response.status === 429) {
          const retryAfter = response.headers.get("Retry-After");
          let seconds = Number(retryAfter);
          if (!Number.isFinite(seconds) && retryAfter) {
            const at = Date.parse(retryAfter);
            if (Number.isFinite(at))
              seconds = Math.max(1, Math.ceil((at - Date.now()) / 1000));
          }
          const waitMsg =
            Number.isFinite(seconds) && seconds > 0
              ? ` Please wait ${Math.ceil(seconds)}s and try again.`
              : " Please wait a moment and try again.";
          const err = Error((detail || "Too many requests.") + waitMsg);
          err.status = 429;
          throw err;
        }
        const err = Error(
          response.status === 409
            ? detail || "State changed. Check the latest update."
            : detail ||
                data.reply ||
                data.error ||
                "Request failed. Please try again.",
        );
        err.status = response.status;
        throw err;
      }
      return data;
    } catch (err) {
      if (controller.signal.aborted) {
        if (timedOut)
          throw Error("Request timed out. Check the latest state.");
        throw err;
      }
      throw err;
    } finally {
      clearTimeout(timeout);
    }
  }
  function postJson(url, body) {
    return request(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
  }

  const [room, setRoom] = useState(null),
    [online, setOnline] = useState(false),
    [busy, setBusy] = useState(false);
  const [error, warn] = useState(""),
    [draft, setDraft] = useState(null),
    [muted, setMuted] = useState(false),
    [tab, setTab] = useState("Chat");
  const [now, setNow] = useState(Date.now()),
    [audio, setAudio] = useState(false);
  const transcriptRef = useRef(null),
    lastPlayed = useRef(null),
    device = useRef(false);
  const [langChoice, setLangChoice] = useState(null);
  const lang =
    langChoice ??
    (room?.briefing?.lang === "hinglish" ? "hinglish" : "en-IN");
  const [adding, setAdding] = useState(false);
  const addTrigger = useRef(null);
  const restoreFocus = useRef(false);
  const [spoken, setSpoken] = useState(null);
  const phase = room?.phase,
    active = phase === "active";
  useEffect(() => {
    if (
      phase === "ringing" ||
      room?.pending ||
      tab !== "Monitors" ||
      !room?.live
    ) {
      restoreFocus.current = false;
      setAdding(false);
    }
  }, [phase, room?.pending, tab, room?.live]);
  useEffect(() => {
    if (adding) restoreFocus.current = true;
    else if (
      restoreFocus.current &&
      room?.live &&
      !room?.pending &&
      phase !== "ringing" &&
      tab === "Monitors" &&
      !addTrigger.current?.disabled
    ) {
      addTrigger.current?.focus();
      restoreFocus.current = false;
    }
  }, [adding, busy, online, room?.pending, room?.phase, room?.live, tab]);
  const input = room && draft?.key === binding(room) ? draft.text : "";
  const latest = room?.transcript.at(-1);
  const monitor = room?.monitor;
  const liveMode = Boolean(monitor);
  const pausedKeys = new Set(
    (room?.monitors || []).filter((m) => m.paused).map(serviceKey),
  );
  const activeServiceKey = monitor?.active_monitor_id
    ? serviceKey({
        host_id: room?.incident_host_id,
        id: monitor.active_monitor_id,
      })
    : null;
  const hasCritical = Boolean(
    room?.services.some(
      (s) => s.status === "critical" && !pausedKeys.has(serviceKey(s)),
    ),
  );
  const subject =
    (activeServiceKey &&
      (room?.services.find((s) => serviceKey(s) === activeServiceKey)?.name ||
        room?.monitors?.find((m) => serviceKey(m) === activeServiceKey)
          ?.name)) ||
    room?.services.find(
      (s) => s.status === "critical" && !pausedKeys.has(serviceKey(s)),
    )?.name ||
    (monitor?.base_probe
      ? monitor.managed
        ? "Demo worker"
        : "HTTP service"
      : "Monitor");
  useEffect(() => {
    const transcript = transcriptRef.current;
    if (transcript) transcript.scrollTop = transcript.scrollHeight;
  }, [latest?.id, tab, phase]);
  useEffect(() => setDraft(null), [active]);
  useEffect(() => {
    if (!notice) return;
    const timeout = setTimeout(() => setNotice(""), 6000);
    return () => clearTimeout(timeout);
  }, [notice, room?.pending?.id]);
  useEffect(() => {
    let socket,
      retry,
      pollTimer,
      deadline,
      failures = 0,
      alive = true,
      halted = false,
      wsActive = false,
      usingFallback = false,
      probe;
    function schedulePoll() {
      clearTimeout(pollTimer);
      if (!alive || halted || wsActive) return;
      pollTimer = setTimeout(probeState, 5000);
    }
    function probeState() {
      if (!alive || halted || wsActive || probe) return;
      probe = new AbortController();
      request("/api/state", { cache: "no-store" }, probe)
        .then((data) => {
          if (!alive || halted || wsActive) return;
          if (data && typeof data.phase === "string") {
            acceptSnapshot(data);
            usingFallback = true;
            setDegraded(true);
            setFailed(false);
            setOnline(true);
            setOriginError("");
            schedulePoll();
          }
        })
        .catch((err) => {
          if (!alive || halted || wsActive) return;
          if (err?.status === 403) {
            halted = true;
            usingFallback = false;
            clearTimeout(retry);
            clearTimeout(pollTimer);
            const message =
              err.message ||
              "Origin mismatch. Open Nightshift from the configured origin.";
            setDegraded(false);
            setOnline(false);
            setFailed(true);
            setOriginError(message);
            warn(message);
            return;
          }
          schedulePoll();
        })
        .finally(() => {
          probe = null;
        });
    }
    function disconnect() {
      clearTimeout(deadline);
      wsActive = false;
      if (socket) {
        socket.onclose = socket.onmessage = socket.onerror = null;
        socket.close();
      }
      if (!alive || halted) return;
      if (!usingFallback) {
        setOnline(false);
        setFailed(true);
      }
      // Browsers hide the HTTP status of a rejected WebSocket handshake.
      probeState();
      const delay = Math.min(
        30000,
        1000 * 2 ** failures++ * (0.85 + Math.random() * 0.3),
      );
      clearTimeout(retry);
      retry = setTimeout(connect, delay);
    }
    function connect() {
      if (!alive || halted) return;
      let fresh = true;
      try {
        socket = new WebSocket(
          (location.protocol === "https:" ? "wss://" : "ws://") +
            location.host +
            "/api/live",
        );
      } catch {
        disconnect();
        return;
      }
      deadline = setTimeout(disconnect, 12000);
      socket.onmessage = (event) => {
        let accepted;
        try {
          accepted = acceptSnapshot(JSON.parse(event.data), fresh);
        } catch {
          disconnect();
          return;
        }
        if (!accepted) return;
        fresh = false;
        wsActive = true;
        usingFallback = false;
        clearTimeout(deadline);
        clearTimeout(pollTimer);
        failures = 0;
        setDegraded(false);
        setOriginError("");
        setFailed(false);
        setOnline(true);
      };
      socket.onclose = socket.onerror = disconnect;
    }
    connect();
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => {
      alive = false;
      clearTimeout(retry);
      clearTimeout(pollTimer);
      clearInterval(timer);
      probe?.abort();
      if (socket) {
        socket.onclose = socket.onmessage = socket.onerror = null;
        socket.close();
      }
      silence();
    };
  }, [attempt]);
  useEffect(() => {
    if (phase !== "ringing" || muted || !audio) return;
    ring();
    const timer = setInterval(ring, 2200);
    return () => clearInterval(timer);
  }, [phase, muted, audio, room?.reminder?.id]);
  // Cancel the previous prompt before a replacement or a resolution is read.
  useEffect(() => {
    silence();
  }, [room?.pending?.id]);
  useEffect(() => {
    if (!active && phase !== "recovered") {
      silence();
      if (phase !== "verifying") device.current = false;
      return;
    }

    if (
      latest?.speaker === "Nightshift" &&
      device.current &&
      !muted &&
      latest.id !== lastPlayed.current
    ) {
      lastPlayed.current = latest.id;
      speak(latest, room.live, warn, onExpired);
    }
  }, [latest?.id, phase, muted, room?.live]);
  async function send(kind, value = "") {
    if (!online || busy || binding(room) !== binding(snapshotRef.current))
      return false;
    if (kind === "approve" || kind === "deny") {
      if (!room.pending?.id || !(room.pending.expires * 1000 > Date.now())) {
        warn("Approval expired. Check the latest update.");
        return false;
      }
    }
    enableSound();
    setAudio(true);
    if (kind === "answer" || kind === "resume") {
      device.current = true;
      setTab("Chat");
    }
    warn("");
    setBusy(true);
    try {
      const data = await postJson("/api/events", {
        kind,
        value,
        revision: room.revision,
        approval: room.pending?.id,
      });
      if (data.snapshot || data.phase) acceptSnapshot(data.snapshot ?? data);
      if (kind === "say" && binding(room) === binding(snapshotRef.current))
        setDraft(null);
      return true;
    } catch (e) {
      warn(e.message);
      return false;
    } finally {
      setBusy(false);
    }
  }
  useEffect(() => {
    if (!spoken) return;
    if (phase === "standby" && !muted) {
      lastPlayed.current = spoken.id;
      speak(spoken, room?.live, warn, onExpired);
    }
    setSpoken(null);
  }, [spoken, phase, muted, room?.live]);

  async function sendMonitorPrompt(text, voice = false) {
    if (!online || busy || binding(room) !== binding(snapshotRef.current))
      return false;
    if (phase === "standby" && room.pending && text !== null) {
      const reply = normalizeReply(text);
      const decision = APPROVE_WORDS.has(reply)
        ? "approve"
        : DENY_WORDS.has(reply)
          ? "deny"
          : null;
      if (decision) {
        const ok = await send(decision);
        if (voice && ok) {
          const line = snapshotRef.current?.transcript?.at(-1);
          if (line?.speaker === "Nightshift") {
            setSpoken(line);
          }
        }
        return ok;
      }
    }
    const briefing = text === null;
    if (voice) {
      enableSound();
      setAudio(true);
    }
    warn("");
    setBusy(true);
    try {
      const data = briefing
        ? await postJson("/api/briefing", { lang })
        : await postJson("/api/monitors/prompt", {
            text,
            revision: room.revision,
          });
      if (data.snapshot && !acceptSnapshot(data.snapshot)) return true;
      const reply = data.snapshot?.transcript?.at(-1);
      if (voice && (data.id || reply?.speaker === "Nightshift")) {
        setSpoken(data.id && data.id !== reply?.id ? { id: data.id } : reply);
      }
      return true;
    } catch (e) {
      warn(e.message);
      return false;
    } finally {
      setBusy(false);
    }
  }
  async function addMonitor(spec) {
    if (addSubmittingRef.current) return false;
    addSubmittingRef.current = true;
    setBusy(true);
    try {
      const data = await postJson("/api/monitors", spec);
      if (data.snapshot) acceptSnapshot(data.snapshot);
      return true;
    } finally {
      addSubmittingRef.current = false;
      setBusy(false);
    }
  }
  async function monitorAction(id, action, duration_sec) {
    if (!online || busy) return;
    if (
      action === "pause" &&
      (id === snapshotRef.current.monitor?.active_monitor_id ||
        (duration_sec && !snapshotRef.current.durable?.enabled))
    )
      return;
    warn("");
    setBusy(true);
    try {
      const url =
        action === "remove"
          ? `/api/monitors/${encodeURIComponent(id)}?revision=${encodeURIComponent(room.revision)}`
          : `/api/monitors/${encodeURIComponent(id)}/${action}`;
      const data = await request(url, {
        method: action === "remove" ? "DELETE" : "POST",
        headers:
          action === "remove"
            ? undefined
            : { "Content-Type": "application/json" },
        body:
          action === "remove"
            ? undefined
            : JSON.stringify({ revision: room.revision, duration_sec }),
      });
      if (data.snapshot) acceptSnapshot(data.snapshot);
    } catch (e) {
      warn(e.message);
    } finally {
      setBusy(false);
    }
  }
  const callClip = useVoice(
    room,
    send,
    warn,
    online,
    busy,
    request,
    room ? binding(room) : "",
  );
  const standby =
    liveMode && room.live && phase === "standby" && tab === "Chat";
  // Heartbeats rotate room.revision. Keep a single-shot recording valid only
  // while this standby session remains visible and connected.
  const standbyClip = useVoice(
    standby
      ? { phase: "active", live: true, revision: binding(room) }
      : { phase: "off" },
    (_, text) => sendMonitorPrompt(text, true),
    warn,
    online,
    busy,
    request,
    standby ? binding(room) : "",
  );
  const clip = standby ? standbyClip : callClip;
  if (!room && failed)
    return (
      <Recovery
        title={originError || "Unable to connect to Nightshift"}
        action="Retry"
        onClick={() => {
          setOriginError("");
          setDegraded(false);
          setFailed(false);
          setAttempt((n) => n + 1);
        }}
      />
    );
  if (!room) return <div className="connecting">Connecting to Nightshift…</div>;
  const disabled = !online || busy || clip.loading || clip.recording;
  const completed = phase === "recovered",
    ringing = phase === "ringing";
  const sound = (
    <button
      className="sound ml-auto"
      aria-label={
        liveMode && !audio
          ? "Enable ringtone"
          : muted
            ? "Unmute speaker"
            : "Mute speaker"
      }
      onClick={() => {
        enableSound();
        setAudio(true);
        silence();
        setMuted(liveMode && !audio ? false : !muted);
      }}
    >
      {liveMode && !audio ? <BellRing /> : muted ? <VolumeX /> : <Volume2 />}
    </button>
  );
  const actions = (
    <div className="actions">
      {liveMode && ringing && <strong>Incoming call · {subject} alert</strong>}
      {ringing && room.reminder && (
        <p className="reminder-chip">
          <BellRing />
          {room.reminder.message}
        </p>
      )}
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
      {!liveMode && phase === "standby" && (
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
    </div>
  );
  const speakingPill = speech ? (
    <button type="button" className="speaking-pill" onClick={silence}>
      <Square />
      <span>{speech.loading ? "Loading audio" : "Speaking"} · Stop</span>
    </button>
  ) : null;
  const errorBanner = error ? (
    <div role="alert" className="error">
      <span>{error}</span>
      <button
        type="button"
        className="icon-btn"
        aria-label="Dismiss"
        onClick={() => warn("")}
      >
        <X />
      </button>
    </div>
  ) : null;
  const quietTitle = hasCritical
    ? "Check your monitors"
    : !monitor?.online
      ? "Waiting for agent"
      : "On standby";
  const conversation = (
    <div className="conversation">
      {liveMode && phase === "standby" && (
        <div className="briefing">
          <button
            disabled={disabled || !!room.pending}
            onClick={() => sendMonitorPrompt(null, true)}
          >
            <Headphones />
            Briefing
          </button>
          <div role="group" aria-label="Briefing language">
            {[
              ["en-IN", "English"],
              ["hinglish", "Hinglish"],
            ].map(([key, label]) => (
              <button
                key={key}
                aria-pressed={lang === key}
                disabled={busy || !!room.pending}
                onClick={() => setLangChoice(key)}
              >
                {label}
              </button>
            ))}
          </div>
        </div>
      )}
      <div ref={transcriptRef} className="transcript" aria-live="polite">
        {liveMode && !room.transcript.length && phase === "standby" && (
          <div className="quiet">
            <Orb phase={phase} />
            <h2>{quietTitle}</h2>
            <div className="quick">
              {[
                "What's using CPU right now?",
                "Watch disk 90%",
                "Watch nginx",
              ].map((text) => (
                <button
                  key={text}
                  disabled={disabled}
                  onClick={() => sendMonitorPrompt(text)}
                >
                  {text}
                </button>
              ))}
            </div>
          </div>
        )}
        {room.transcript.map((line) => (
          <div
            className={line.speaker === "You" ? "line mine" : "line"}
            key={line.id}
          >
            {!liveMode && <strong>{line.speaker}</strong>}
            {line.text}
            {(!liveMode || room.live) && line.speaker === "Nightshift" && (
              <button
                type="button"
                aria-label={
                  speech?.id === line.id ? "Stop audio" : "Listen to reply"
                }
                disabled={
                  speech?.id !== line.id &&
                  (callClip.loading ||
                    standbyClip.loading ||
                    callClip.recording ||
                    standbyClip.recording)
                }
                className="replay"
                onClick={() => {
                  if (speech?.id === line.id) return silence();
                  enableSound();
                  setAudio(true);
                  lastPlayed.current = line.id;
                  speak(line, room.live, warn, onExpired);
                }}
              >
                {speech?.id === line.id ? (
                  <>
                    <Square /> Stop
                  </>
                ) : (
                  <>
                    <Volume2 /> Listen
                  </>
                )}
              </button>
            )}
          </div>
        ))}
      </div>
      {active && room.live && (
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
      {active && !room.pending && (
        <div className="quick">
          {["Check status", room.repair].filter(Boolean).map((t) => (
            <button key={t} disabled={disabled} onClick={() => send("say", t)}>
              {t}
              <ChevronRight />
            </button>
          ))}
        </div>
      )}
      {liveMode && (phase === "paused" || completed) && actions}
      {notice && (
        <p className="note muted" role="status">
          {notice}
        </p>
      )}
      {liveMode && errorBanner}
      {clip.state === "recording" && !clip.automatic && (
        <div className="recording-strip" role="status">
          <b className="dot block pulse" aria-hidden="true" />
          <div className="recording-meta">
            <strong>Recording</strong>
            <code>{clip.remaining}s left</code>
          </div>
          <button type="button" className="discard" onClick={clip.stop}>
            Discard
          </button>
          <button type="button" className="send-clip" onClick={clip.toggle}>
            Send
          </button>
        </div>
      )}
      {(active || phase === "standby") && (
        <form
          onSubmit={async (e) => {
            e.preventDefault();
            const text = input.trim();
            if (!text) return;
            if (active) send("say", text);
            else if (
              (await sendMonitorPrompt(text)) &&
              binding(room) === binding(snapshotRef.current)
            )
              setDraft(null);
          }}
        >
          {(active || standby) && (
            <button
              type="button"
              disabled={busy || clip.loading || !online || clip.automatic}
              className={clip.recording ? "recording" : ""}
              aria-label={
                clip.recording ? "Send voice message" : "Record voice message"
              }
              onClick={clip.toggle}
            >
              {clip.recording ? <Square /> : <Mic />}
            </button>
          )}
          <input
            aria-label={active ? "Call reply" : "Message Nightshift"}
            disabled={disabled}
            value={input}
            onChange={(e) => {
              setNotice("");
              setDraft({ key: binding(room), text: e.target.value });
            }}
            maxLength={400}
            placeholder={
              !active
                ? clip.recording
                  ? "Recording · tap stop to send"
                  : clip.loading
                    ? "Processing voice…"
                    : room.pending
                      ? "Confirm or cancel…"
                      : "Ask Nightshift or add a monitor…"
                : clip.state === "speaking"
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
          {active && (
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
          )}
        </form>
      )}
    </div>
  );
  return (
    <div data-phase={phase} className={liveMode ? "shell console" : "shell"}>
      <header>
        <div className="toolbar">
          <div className="brand">
            <BrandMark />
            Nightshift
          </div>
          <span className={"mode" + (liveMode ? " live" : "")}>
            {liveMode ? <Radio /> : <Boxes />}
            {liveMode ? "Live" : "Sandbox"}
          </span>
          <div
            className={
              "ml-auto connection " +
              (online ? (degraded ? "confirm" : "safe") : "block")
            }
            title={
              degraded
                ? "WebSocket unavailable; using HTTP polling fallback"
                : undefined
            }
          >
            <b className="dot" aria-hidden="true" />
            {online ? (degraded ? "Polling" : "Connected") : "Reconnecting"}
          </div>
          {liveMode && sound}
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
        {liveMode && (
          <>
            <nav aria-label="Live monitor">
              {[
                ["Chat", MessageCircle],
                ["Monitors", Activity],
                ["Activity", History],
              ].map(([label, Icon]) => (
                <button
                  key={label}
                  aria-current={tab === label ? "page" : undefined}
                  onClick={() => setTab(label)}
                >
                  <Icon />
                  {label}
                  {label === "Monitors" && hasCritical && (
                    <b
                      className="dot block"
                      role="img"
                      aria-label="Critical monitor"
                    />
                  )}
                  {label === "Activity" &&
                    (room.pending ||
                      room.durable?.tasks?.some((t) =>
                        [
                          "sleeping",
                          "running",
                          "pending",
                          "waiting",
                          "completing",
                          "scheduled",
                        ].includes(t.status),
                      )) && (
                      <b
                        className="dot confirm"
                        role="img"
                        aria-label="Pending activity"
                      />
                    )}
                </button>
              ))}
            </nav>
            {ringing && <div role="alert">{actions}</div>}
            <Approval
              pending={room.pending}
              send={send}
              disabled={disabled}
              now={now}
            />
            {!ringing && phase !== "standby" && (
              <div className="call-status">
                <Phone />
                {phaseNames[phase]} · {subject}
                {phase === "verifying" &&
                  " · " + Math.min(3, monitor.successes || 0) + "/3"}
                {tab !== "Chat" && (clip.automatic || clip.recording) && (
                  <button onClick={clip.stop}>
                    <MicOff />
                    Stop listening
                  </button>
                )}
                {tab !== "Chat" && (
                  <button onClick={() => setTab("Chat")}>View call</button>
                )}
              </div>
            )}
            {speakingPill}
            {tab === "Chat" ? (
              conversation
            ) : (
              <>
                {errorBanner}
                <div className="tab-body" key={tab}>
                  {tab === "Monitors" ? (
                    <>
                      <MonitorOverview
                        monitor={monitor}
                        hosts={room.hosts ?? (room.host ? [room.host] : [])}
                      />
                      <button
                        ref={addTrigger}
                        className="primary add ml-auto"
                        disabled={
                          disabled || !room.live || !!room.pending || ringing
                        }
                        onClick={() => setAdding(true)}
                      >
                        <Plus />
                        Add monitor
                      </button>
                      {!room.live && (
                        <p className="muted note">
                          Requires SARVAM_API_KEY on controller
                        </p>
                      )}
                      {adding && (
                        <AddMonitor
                          close={() => setAdding(false)}
                          disabled={
                            disabled || !room.live || !!room.pending || ringing
                          }
                          submit={addMonitor}
                          onError={warn}
                        />
                      )}
                      <Health
                        key={ringing ? "ringing" : "checks"}
                        services={room.services}
                        monitors={room.monitors}
                        onMonitorAction={monitorAction}
                        activeId={monitor.active_monitor_id}
                        activeHostId={room.incident_host_id}
                        canSnooze={room.durable?.enabled}
                        durableOnline={room.durable?.online}
                        disabled={
                          disabled || !room.live || !!room.pending || ringing
                        }
                      />
                      {!room.services.length && (
                        <div className="empty-monitors">
                          <p className="muted note">
                            Add a monitor here or ask Nightshift in Chat.
                          </p>
                          <button type="button" onClick={() => setTab("Chat")}>
                            <MessageCircle />
                            Go to Chat
                          </button>
                        </div>
                      )}
                    </>
                  ) : (
                    <>
                      <Gate room={room} />
                      <Detective
                        incidentId={room.incident_id}
                        report={room.durable?.detective}
                      />
                      <DurableWorkflows durable={room.durable} now={now} />
                      <Audit audit={room.audit} />
                    </>
                  )}
                </div>
              </>
            )}
          </>
        )}

        {!liveMode && (
          <>
            <div className="sim">
              <div>
                <h1>On-call console</h1>
                <p className="muted">
                  Trigger an incident to test the response.
                </p>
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
            {errorBanner}
            <div className="gridwrap">
              <section className={"panel call " + phase}>
                <div className="heading">
                  <Headphones />
                  Voice channel
                  {sound}
                </div>
                <div className="hero">
                  <Orb phase={phase} />
                  <h2>
                    {busy && phase === "standby"
                      ? "Checking services…"
                      : phaseNames[phase]}
                  </h2>
                  <p>
                    {
                      {
                        standby: "All systems healthy",
                        ringing: subject + " alert",
                        paused: "Incident still open",
                        recovered: latest?.text,
                        active:
                          (room.triage || "Live diagnosis") +
                          " · " +
                          (room.live ? "Sarvam voice" : "Device speech"),
                        verifying: "Waiting for three healthy samples",
                        investigating: subject,
                      }[phase]
                    }
                  </p>
                </div>
                {speakingPill}
                {active ? (
                  conversation
                ) : ringing ? (
                  <div role="alert">{actions}</div>
                ) : (
                  actions
                )}
              </section>
              <aside>
                <Health services={room.services} disabled={disabled} />
                <Approval
                  pending={room.pending}
                  send={send}
                  disabled={disabled}
                  now={now}
                />
                <Gate room={room} />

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
              <span>Simulated services only</span>
            </footer>
          </>
        )}
      </main>
    </div>
  );
}
createRoot(document.getElementById("root")).render(
  <ErrorBoundary>
    <App />
  </ErrorBoundary>,
);
