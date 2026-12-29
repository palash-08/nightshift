import React, { useState, useEffect, useLayoutEffect, useRef } from "react";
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
  Copy,
  Cpu,
  Database,
  Eye,
  EyeOff,
  Globe,
  HardDrive,
  Headphones,
  History,
  LoaderCircle,
  LogOut,
  Mic,
  MicOff,
  Moon,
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
  Sun,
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
const briefingLanguages = [
  ["en-IN", "EN"],
  ["hinglish", "Hinglish"],
  ["hi-IN", "हिन्दी"],
  ["mr-IN", "मराठी"],
  ["ta-IN", "தமிழ்"],
];
const briefingLangKey = "nightshift-briefing-lang";
const supportedLanguage = (lang) =>
  briefingLanguages.some(([key]) => key === lang) ? lang : null;

function savedBriefingLanguage() {
  try {
    return supportedLanguage(localStorage.getItem(briefingLangKey));
  } catch {
    return null;
  }
}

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
  standby: "Ready",
  ringing: "Incoming call",
  paused: "Call ended",
  recovered: "Recovered",
  active: "On call",
  verifying: "Verifying recovery",
  investigating: "Investigating",
};
const policyNames = {
  assisted: "Assisted",
  autonomous: "Autonomous",
  observe: "Observe",
};
const metricNames = {
  cpu_percent: "CPU",
  memory_percent: "Memory",
  disk_percent: "Disk",
};
const kindNames = {
  http: "HTTP",
  tcp: "TCP",
  metric: "Metric",
  systemd: "Systemd",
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
      <path d="M15 13h4l2-6 4 10 2-4h3" />
    </svg>
  );
}

function savedTheme() {
  try {
    return localStorage.getItem("nightshift-theme") === "dark"
      ? "dark"
      : "light";
  } catch {
    return "light";
  }
}

function ThemeToggle({ theme, onChange }) {
  const dark = theme === "dark";
  const next = dark ? "light" : "dark";
  const label = `Switch to ${next} theme`;
  return (
    <button
      type="button"
      className="theme-toggle"
      aria-label={label}
      title={label}
      onClick={() => onChange(next)}
    >
      {dark ? <Sun /> : <Moon />}
    </button>
  );
}

function StatusDot({ phase, critical, waiting }) {
  const tone =
    critical || phase === "ringing"
      ? "block"
      : waiting || phase === "active"
        ? "muted"
        : ["paused", "verifying", "investigating"].includes(phase)
          ? "confirm"
          : "safe";
  return <span className={`dot status-dot ${tone}`} aria-hidden="true" />;
}

const serviceKey = (item) => `${item?.host_id || "default"}:${item?.id}`;
const NAME_RE = /^[a-zA-Z0-9][a-zA-Z0-9 _.:/()%-]{0,47}$/;
const UNIT_RE = /^[a-zA-Z0-9@_][a-zA-Z0-9@_.-]{0,79}\.service$/;
const APPROVE_WORDS = new Set([
  "confirm",
  "approve",
  "yes",
  "yes approve",
  "haan",
  "haan kar de",
  "haan restart kar de",
  "हाँ",
  "हां",
  "हाँ कर दे",
  "हाँ restart कर दे",
  "हां restart कर दे",
]);
const DENY_WORDS = new Set([
  "cancel",
  "deny",
  "no",
  "stop",
  "nahi",
  "नहीं",
  "नही",
]);
const TERMINAL_STATUSES = new Set([
  "terminal",
  "completed",
  "failed",
  "faulted",
  "cancelled",
  "canceled",
  "aborted",
  "succeeded",
  "done",
  "orphaned",
]);
function normalizeReply(text) {
  return text
    .toLowerCase()
    .replaceAll(",", " ")
    .replace(/\s+/g, " ")
    .replace(/^[ .?!।]+|[ .?!।]+$/g, "");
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

function resumeTime(ms) {
  const date = new Date(ms);
  return date.toLocaleString(undefined, {
    ...(date.toDateString() !== new Date().toDateString() && {
      month: "short",
      day: "numeric",
    }),
    hour: "2-digit",
    minute: "2-digit",
  });
}

function monitorDescription(meta, displayName, detail) {
  const isMetric = meta.kind === "metric";
  const label = isMetric ? metricNames[meta.target] : meta.target;
  return [
    kindNames[meta.kind] || meta.kind,
    meta.interval && `${meta.interval}s`,
    label && !displayName.toLowerCase().includes(label.toLowerCase()) && label,
    isMetric && meta.target === "disk_percent" && meta.mount,
    isMetric &&
      Number.isFinite(meta.threshold) &&
      !/[<>]=?\s*\d+(?:\.\d+)?%/.test(detail) &&
      `Threshold ${meta.threshold}%`,
    meta.paused &&
      Number.isFinite(meta.unpause_at) &&
      `Resumes ${resumeTime(meta.unpause_at)}`,
  ]
    .filter(Boolean)
    .join(" · ");
}

function MetricMini({ meta, detail }) {
  const parsedPct = Number.isFinite(meta.value)
    ? meta.value
    : Number(detail?.match(/(\d+(?:\.\d+)?)\s*%/)?.[1]);
  if (!Number.isFinite(parsedPct)) return null;
  const { threshold } = meta;
  const tone = !Number.isFinite(threshold)
    ? "muted"
    : parsedPct >= threshold
      ? "block"
      : parsedPct >= threshold - 10
        ? "confirm"
        : "safe";
  return (
    <div
      className={`metric-mini relative ${tone}`}
      aria-hidden="true"
      title={Number.isFinite(threshold) ? `Threshold ${threshold}%` : undefined}
    >
      <div
        className="metric-mini-bar"
        style={{ width: `${Math.min(100, Math.max(0, parsedPct))}%` }}
      />
      {Number.isFinite(threshold) && (
        <span
          className="absolute inset-y-0 border-l border-current"
          style={{ left: `${threshold}%` }}
        />
      )}
    </div>
  );
}

function Health({
  services,
  monitors,
  onMonitorAction,
  onAdd,
  addTrigger,
  live,
  onChat,
  disabled,
  activeId,
  activeHostId,
  fleet,
  busy,
  canSnooze,
  durableOnline,
}) {
  const [pauseKey, setPauseKey] = useState(null);
  const pauseTrigger = useRef(null);
  const [filter, setFilter] = useState("All");
  const [query, setQuery] = useState("");
  const list = services || [];
  const dynamicById = Object.fromEntries(
    (monitors || []).map((m) => [serviceKey(m), m]),
  );
  const scope = fleet ? " · All hosts" : "";
  const pauseMeta = pauseKey ? dynamicById[pauseKey] : null;
  useEffect(() => {
    if (
      pauseKey &&
      (!pauseMeta || pauseMeta.id === activeId || pauseMeta.paused)
    )
      setPauseKey(null);
    if (!pauseKey && !disabled && pauseTrigger.current) {
      pauseTrigger.current.focus();
      pauseTrigger.current = null;
    }
  }, [pauseKey, activeId, pauseMeta, disabled]);
  const large = onMonitorAction && list.length > 8;
  const search = large ? query.trim().toLowerCase() : "";
  const rank = (s) =>
    dynamicById[serviceKey(s)]?.paused
      ? 2
      : s.status === "critical"
        ? 0
        : s.status === "unknown"
          ? 1
          : 3;
  const enabled = list.filter((s) => !dynamicById[serviceKey(s)]?.paused);
  const healthy = enabled.filter((s) => s.status === "healthy").length;
  const counts = {
    All: list.length,
    Issues: enabled.filter((s) => rank(s) < 2).length,
    Paused: list.length - enabled.length,
  };
  const visible = onMonitorAction
    ? list
        .filter((s) => {
          if (filter === "Paused" && rank(s) !== 2) return false;
          if (filter === "Issues" && rank(s) >= 2) return false;
          if (!search) return true;
          const meta = dynamicById[serviceKey(s)];
          return [
            s.name,
            s.host_id,
            meta?.name,
            meta?.target,
            meta?.mount,
            meta?.kind,
            metricNames[meta?.target],
            !meta && s.id === "worker" && "HTTP base probe",
          ]
            .filter(Boolean)
            .join(" ")
            .toLowerCase()
            .includes(search);
        })
        .sort((a, b) => rank(a) - rank(b))
    : list;
  const tone = !enabled.length
    ? ""
    : healthy === enabled.length
      ? "safe"
      : enabled.some((s) => s.status === "critical")
        ? "block"
        : "confirm";
  const kindIcon = (s, meta) => {
    if (
      meta?.kind === "http" ||
      (onMonitorAction && !meta && s.id === "worker")
    )
      return Globe;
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
        {busy && <Working />}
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
      {onMonitorAction && (
        <>
          <div className="monitors-bar">
            <div className="filters" role="group" aria-label="Filter monitors">
              {Object.entries(counts).map(([label, count]) => (
                <button
                  type="button"
                  key={label}
                  aria-pressed={filter === label}
                  onClick={() => setFilter(label)}
                >
                  {label} ({count})
                </button>
              ))}
            </div>
            {large && (
              <input
                type="search"
                className="monitor-search"
                aria-label="Search monitors"
                placeholder="Search monitors…"
                value={query}
                onChange={(event) => setQuery(event.target.value)}
              />
            )}
            <button
              type="button"
              ref={addTrigger}
              className="primary add ml-auto"
              disabled={disabled}
              onClick={onAdd}
            >
              <Plus />
              Add monitor
            </button>
          </div>
          {!live && (
            <p className="muted note">
              Live checks require an API key on the controller.
            </p>
          )}
          {!list.length ? (
            <div className="empty-monitors">
              <p className="muted note">
                Add a monitor here or ask Nightshift in Chat.
              </p>
              <button type="button" onClick={onChat}>
                <MessageCircle />
                Go to Chat
              </button>
            </div>
          ) : (
            !visible.length && (
              <div className="empty-monitors">
                <p className="muted note" role="status">
                  {search
                    ? `No monitors match “${query.trim()}”.`
                    : filter === "Paused"
                      ? "No monitors are paused."
                      : "No monitors have issues."}
                </p>
                <button
                  type="button"
                  onClick={() => {
                    setFilter("All");
                    setQuery("");
                  }}
                >
                  Clear filter
                </button>
              </div>
            )
          )}
        </>
      )}
      {visible.length > 0 && (
        <div className={"services" + (visible.length === 1 ? " single" : "")}>
          {visible.map((s) => {
            const rowKey = serviceKey(s);
            const meta = dynamicById[rowKey];
            const Icon = kindIcon(s, meta);
            const locked = s.id === activeId;
            const displayName = s.name || meta?.name || s.id;
            const description =
              meta && monitorDescription(meta, displayName, s.detail);
            const hostPrefix =
              s.host_id &&
              s.host_id !== "default" &&
              !displayName.startsWith(`${s.host_id} · `)
                ? `${s.host_id} · `
                : "";
            const actionLabel = fleet
              ? `${meta?.name || displayName}${scope}`
              : `${hostPrefix}${displayName}`;
            return (
              <div
                key={rowKey}
                className={"service " + (meta?.paused ? "paused" : s.status)}
                title={description || s.detail}
              >
                <span className="service-icon">
                  <Icon />
                </span>
                <div className="service-meta">
                  <strong>{displayName}</strong>
                  {onMonitorAction && !meta && s.id === "worker" && (
                    <span className="base-badge">Base probe</span>
                  )}
                  {locked && (
                    <span className="tiny confirm">
                      {fleet && activeHostId && activeHostId !== s.host_id
                        ? "Locked by incident on " + activeHostId
                        : "Active incident"}
                    </span>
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
                  {description && <code className="target">{description}</code>}
                  {meta?.kind === "metric" && !meta.paused && (
                    <MetricMini meta={meta} detail={s.detail} />
                  )}
                </div>
                {meta && onMonitorAction && (
                  <div className="service-actions ml-auto">
                    {fleet && <span className="scope">All hosts</span>}
                    <button
                      type="button"
                      className="icon-btn"
                      disabled={disabled || locked}
                      title={meta.paused ? "Resume" : "Pause or snooze"}
                      aria-label={
                        meta.paused
                          ? `Resume ${actionLabel}`
                          : `Pause or snooze ${actionLabel}`
                      }
                      onClick={(event) => {
                        if (meta.paused)
                          return onMonitorAction(meta.id, "resume");
                        pauseTrigger.current = event.currentTarget;
                        setPauseKey(rowKey);
                      }}
                    >
                      {meta.paused ? <Play /> : <Pause />}
                    </button>
                    <button
                      type="button"
                      className="icon-btn remove"
                      title="Request removal (requires confirmation)"
                      disabled={disabled || locked}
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
      )}
      {pauseMeta && pauseMeta.id !== activeId && !pauseMeta.paused && (
        <Sheet
          title={"Pause or snooze " + pauseMeta.name + scope}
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
                type="button"
                aria-label={(seconds ? "Snooze " + label : label) + scope}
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
function HostCard({ stats, id, online }) {
  const available = stats.metrics_available !== false && stats.cpu_pct != null;
  return (
    <section className={"panel" + (!online ? " offline-host" : "")}>
      <div className="heading">
        <Server />
        {id}
        <span className={"ml-auto connection " + (online ? "safe" : "block")}>
          <b className="dot" aria-hidden="true" />
          {online ? "Online" : "Offline"}
        </span>
      </div>
      {!online && (
        <p className="note host-meta confirm">
          {Number.isFinite(stats.last_seen_ms)
            ? `Last seen ${clock(stats.last_seen_ms)}`
            : "Heartbeat lost"}
          {available ? " · Last known metrics" : ""}
        </p>
      )}
      {!available ? (
        <p className="note muted">
          {online ? "Waiting for host metrics…" : "No host metrics available."}
        </p>
      ) : (
        <>
          <div className="bars host-summary-grid">
            {[
              ["CPU", stats.cpu_pct],
              ["Memory", stats.mem_pct],
              ["Disk", stats.disk_pct],
            ].map(([label, value]) => (
              <div
                key={label}
                className={
                  value >= 90 ? "block" : value >= 75 ? "confirm" : "muted"
                }
              >
                <div className="flex justify-between items-center">
                  {label}
                  <code>{metric(value)}</code>
                </div>
                {Number.isFinite(value) && (
                  <div className="track">
                    <div style={{ width: value + "%" }} />
                  </div>
                )}
                {label === "Memory" &&
                  Number.isFinite(stats.mem_gb) &&
                  Number.isFinite(stats.total_gb) && (
                    <small className="muted">
                      {metric(stats.mem_gb, 1, "")} /{" "}
                      {metric(stats.total_gb, 1, " GB")}
                    </small>
                  )}
              </div>
            ))}
            <div className="muted">
              <div className="flex justify-between items-center">
                Load
                <code>
                  {metric(stats.load_1, 2, "")} / {metric(stats.load_5, 2, "")}
                </code>
              </div>
              <small>1m / 5m</small>
            </div>
          </div>
          {[
            ["CPU", stats.top_cpu],
            ["Memory", stats.top_mem],
          ].map(
            ([label, list]) =>
              list?.length > 0 && (
                <div className="processes" key={label}>
                  Top {label}
                  {list.slice(0, 3).map((p, index) => (
                    <code key={index}>
                      {p.name}{" "}
                      {label === "CPU"
                        ? metric(p.cpu)
                        : metric(p.mem_mb, 0, " MB")}
                    </code>
                  ))}
                </div>
              ),
          )}
        </>
      )}
    </section>
  );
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
          <small className="muted">
            {hosts.length} {hosts.length === 1 ? "host" : "hosts"}
          </small>
          {monitor.policy && (
            <span className="muted rounded-full bg-[var(--control)] px-2 py-0.5">
              {policyNames[monitor.policy]}
            </span>
          )}
        </div>
        {monitor.managed && (
          <p>
            Managed worker ·{" "}
            {monitor.attempted ? "Restart attempted" : "No restart yet"}
          </p>
        )}
      </div>
      {hosts.length > 0 && (
        <div className="fleet">
          {hosts.map((stats, i) => {
            const id = stats.id || "Host " + (i + 1);
            return (
              <HostCard
                key={id}
                id={id}
                stats={stats}
                online={stats.online ?? monitor.online}
              />
            );
          })}
        </div>
      )}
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
      onMouseDown={(e) => {
        if (e.target === ref.current) close();
      }}
    >
      <div className="sheet">
        <div className="heading">
          {title}
          <button
            type="button"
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

function Working() {
  return (
    <span role="status" className="working">
      <LoaderCircle aria-hidden="true" />
      <span className="sr-only">Working…</span>
    </span>
  );
}

function AddMonitor({ close, disabled, busy, submit, onError }) {
  const [kind, setKind] = useState("http");
  const [metric, setMetric] = useState("cpu_percent");
  const [error, setError] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const submittingRef = useRef(false);
  const nameInput = useRef(null);
  const mountedRef = useRef(true);
  useEffect(() => {
    // React's initial autoFocus runs before the dialog is open.
    nameInput.current?.focus();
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
            ref={nameInput}
            autoFocus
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
                {k === "metric" ? "Host metric" : kindNames[k]}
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
                {Object.entries(metricNames).map(([value, label]) => (
                  <option key={value} value={value}>
                    {label}
                  </option>
                ))}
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
        <button
          type="submit"
          disabled={disabled || submitting}
          className="primary"
        >
          {busy || submitting ? "Working…" : "Add monitor"}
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
  guidance,
  action = "Reload console",
  onClick = () => location.reload(),
}) {
  return (
    <div className="connecting">
      <section className="panel recovery" role="alert">
        <h2>{title}</h2>
        {guidance && <p className="muted note">{guidance}</p>}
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

function Approval({ pending: p, send, disabled, now, fleet }) {
  if (!p) return null;
  const seconds = Number.isFinite(p.expires)
    ? Math.max(0, Math.ceil(p.expires - now / 1000))
    : 0;
  const urgent = seconds <= 10;
  const locked = disabled || !seconds || !p.id;
  return (
    <div className="approval" role="region" aria-label="Approval required">
      <div>
        <strong>
          {p.label}
          {fleet && p.kind === "monitor" ? " · All hosts" : ""}?
        </strong>{" "}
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

const outcomeLabels = {
  approved: "Approved",
  denied: "Denied",
  expired: "Approval expired",
  cancelled: "Approval cancelled",
  blocked: "Request blocked",
  safe: "Allowed",
};

function gateStatus(room) {
  const { decision, pending } = room;
  const outcome = decision?.outcome;
  if (outcome && outcomeLabels[outcome]) return outcomeLabels[outcome];
  if (pending)
    return pending.expires * 1000 <= Date.now()
      ? "Approval expired"
      : "Awaiting approval";
  if (outcome === "pending") return "Approval no longer active";
  if (decision?.tier === "block") return "Request blocked";
  if (decision?.tier === "safe") return "Allowed";
  if (room.phase === "recovered") return "Recovery verified";
  return decision ? "No active approval" : "Waiting for a request";
}

function prismLatency(decision) {
  return Number.isFinite(decision?.latency_ms) && decision.latency_ms >= 0
    ? `Prism · ${decision.latency_ms} ms`
    : null;
}

function Gate({ room }) {
  const { decision: d } = room;
  const latency = prismLatency(d);
  return (
    <section className="panel gate">
      <div className="heading">
        <ShieldCheck />
        Safety gate{" "}
        <span className="gate-badges">
          <span className={"tiny " + (d?.tier || "")}>
            {d?.source || (room.live ? "Prism enabled" : "Local rules")}
          </span>
          {latency && <span className="tiny">{latency}</span>}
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
        {gateStatus(room)}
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
                  ? ["Detective", Search, "muted"]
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
        <p className="muted note">No workflows in progress.</p>
      )}
    </section>
  );
}

// Export only display fields. Scrub credentials again before sharing free text
// and keep each field on a single line of Markdown.
function summaryText(value) {
  return String(value)
    .replace(
      /\b(?:authorization|cookie|set-cookie)["']?\s*[:=][^\r\n]*/gi,
      "[redacted]",
    )
    .replace(/\b(?:bearer|basic)\s+\S+|\b\w+:\/\/\S+/gi, "[redacted]")
    .replace(
      /\b[\w-]*(?:token|password|passwd|pwd|secret|key|session(?:[-_]?id)?|sid|signature|sig)["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|\S+)/gi,
      "[redacted]",
    )
    .replace(
      /\b(?:sk-[\w-]+|eyJ[\w-]+\.[\w-]+\.[\w-]*|gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[abprs]-[A-Za-z0-9-]{10,}|AIza[A-Za-z0-9_-]{35}|glpat-[A-Za-z0-9_-]{20,}|npm_[A-Za-z0-9]{20,})/g,
      "[redacted]",
    )
    .replace(
      /\b(?:hooks\.slack\.com\/services\/\S+|discord(?:app)?\.com\/api\/webhooks\/\S+|api\.telegram\.org\/bot[^\s/]+)|\/webhooks?\/[A-Za-z0-9._~-]{12,}/gi,
      "[redacted]",
    )
    .replace(
      /[?&](?:auth|pass|pat|apikey|api[-_]?key|api[-_]?subscription[-_]?key|access[-_]?(?:token|key)|client[-_]?secret|token|key|secret|sig|signature|password|passwd|pwd|session(?:[-_]?id)?|sid|code|jwt|credential|creds)=[^&\s#"')]+/gi,
      "[redacted]",
    )
    .replace(
      /(?<![0-9.])(?:10(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}|(?:172\.(?:1[6-9]|2\d|3[01])|192\.168|100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7]))(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2})(?![0-9.])/g,
      "[private-ip]",
    )
    .replace(/\s+/g, " ")
    .replace(/[\\`*[\]<>]/g, "\\$&");
}

function incidentSummary(room) {
  const { decision, audit, incident_id, scenario } = room;
  const hosts = room.hosts ?? (room.host ? [room.host] : []);
  const hostSummary = room.monitor
    ? `${hosts.filter((h) => h.online).length}/${hosts.length} online`
    : "Sandbox";
  const checks = room.services ?? room.monitors ?? [];
  const paused = new Set(
    (room.monitors ?? []).filter((m) => m.paused).map(serviceKey),
  );
  const counts = { healthy: 0, critical: 0, unknown: 0, paused: 0 };
  for (const check of checks) {
    if (paused.has(serviceKey(check))) counts.paused++;
    else if (check.status === "healthy") counts.healthy++;
    else if (check.status === "critical") counts.critical++;
    else counts.unknown++;
  }
  const gate = [decision?.tier, gateStatus(room), prismLatency(decision)]
    .filter(Boolean)
    .join(" · ");
  const report = room.durable?.detective;
  const previous =
    report && (!incident_id || report.incident_id !== incident_id);
  const timeline = [...audit].reverse().map((entry) => {
    const date = new Date(entry.at ?? NaN);
    const time = Number.isFinite(date.getTime())
      ? date.toISOString().slice(0, 19).replace("T", " ")
      : "Time unknown";
    return `- ${time} · ${summaryText(entry.tier || "info")} · ${summaryText(entry.message)}`;
  });
  const lastResolved = room.last_resolved;
  const incidentLabel = incident_id
    ? incident_id
    : lastResolved
      ? `None (last resolved: ${[lastResolved.id, lastResolved.host_id, lastResolved.name].filter(Boolean).join(" · ")})`
      : "None";
  return [
    "# Nightshift incident summary",
    "",
    `- **Phase** ${summaryText(phaseNames[room.phase] || room.phase)}`,
    `- **Incident** ${summaryText(incidentLabel)}`,
    `- **Scenario** ${summaryText(scenario || "None")}`,
    `- **Hosts** ${hostSummary}`,
    `- **Monitors** ${checks.length} total · ${counts.healthy} healthy · ${counts.critical} critical · ${counts.unknown} unknown · ${counts.paused} paused`,
    `- **Safety gate** ${summaryText(gate)}`,
    "",
    `## Detective brief${previous ? " (previous incident)" : ""}`,
    "",
    summaryText(report?.brief || "No brief available."),
    "",
    "## Timeline (UTC)",
    "",
    ...(timeline.length ? timeline : ["No activity recorded."]),
  ].join("\n");
}

function Audit({ room }) {
  const { audit } = room;
  const [copied, setCopied] = useState(false);
  const [manualCopy, setManualCopy] = useState("");
  useEffect(() => {
    if (!copied) return;
    const timer = setTimeout(() => setCopied(false), 2000);
    return () => clearTimeout(timer);
  }, [copied]);

  async function copySummary() {
    let summary;
    try {
      const response = await fetch("/api/export/postmortem", {
        cache: "no-store",
        signal: AbortSignal.timeout(8000),
      });
      if (!response.ok) throw Error("Export unavailable");
      const data = await response.json();
      if (typeof data?.markdown !== "string" || !data.markdown.trim())
        throw Error("Empty export");
      summary = data.markdown;
    } catch {
      summary = incidentSummary(room);
    }
    try {
      await navigator.clipboard.writeText(summary);
      setManualCopy("");
      setCopied(true);
    } catch {
      setManualCopy(summary);
    }
  }

  return (
    <section className="panel audit">
      <div className="heading">
        <History />
        Activity log <code className="muted">{audit.length}</code>
        <button
          type="button"
          className="copy-summary"
          onClick={copySummary}
          disabled={copied}
        >
          {copied ? <Check /> : <Copy />}
          <span aria-live="polite">{copied ? "Copied" : "Copy summary"}</span>
        </button>
      </div>
      {manualCopy && (
        <label className="manual-copy">
          Clipboard unavailable. Select and copy the Markdown below.
          <textarea
            readOnly
            autoFocus
            rows={5}
            value={manualCopy}
            onFocus={(event) => event.target.select()}
          />
        </label>
      )}
      <div className="entries">
        {audit.length ? (
          audit.map((entry, i) => (
            <div key={i} className="entry">
              <code>{clock(entry.at)}</code>
              <b
                className={"dot " + entry.tier}
                role="img"
                aria-label={entry.tier || "info"}
              />
              <span>{entry.message}</span>
            </div>
          ))
        ) : (
          <div className="empty">Incidents and actions will appear here.</div>
        )}
      </div>
    </section>
  );
}

async function authRequest(action, credentials) {
  const response = await fetch("/api/auth/" + action, {
    method: action === "session" ? "GET" : "POST",
    cache: "no-store",
    signal: AbortSignal.timeout(12000),
    ...(credentials && {
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(credentials),
    }),
  });
  if (!response.ok) {
    const error = Error(
      "Unable to reach Nightshift. Check your connection and try again.",
    );
    if (response.status === 401)
      error.message = "Incorrect username or password. Try again.";
    if (response.status === 403)
      error.message =
        "This address isn’t allowed. Open Nightshift from its configured address.";
    if (response.status === 429) {
      const seconds = Number(response.headers.get("Retry-After")) || 30;
      error.message = `Too many attempts. Try again in ${seconds} seconds.`;
    }
    error.status = response.status;
    throw error;
  }
  const data = await response.json();
  if (
    action === "logout"
      ? data.ok !== true
      : typeof data.auth_required !== "boolean" ||
        typeof data.authenticated !== "boolean"
  )
    throw Error();
  return data;
}

function SignIn({ message, demoLogin, onSignedIn }) {
  const [error, setError] = useState(message);
  const [visible, setVisible] = useState(false);
  const [busy, setBusy] = useState(false);
  const password = useRef(null);

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    const fields = new FormData(event.currentTarget);
    setBusy(true);
    setError("");
    try {
      const session = await authRequest("login", Object.fromEntries(fields));
      if (!session.authenticated) throw Error();
      onSignedIn(session);
    } catch (err) {
      setError(
        err.status
          ? err.message
          : "Can’t reach Nightshift. Check your connection and try again.",
      );
      if (err.status === 401) password.current.value = "";
      setVisible(false);
      setBusy(false);
      password.current.focus();
      password.current.select();
    }
  }

  async function signInDemo() {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const session = await authRequest("demo");
      if (!session.authenticated) throw Error();
      onSignedIn(session);
    } catch (err) {
      setError(
        err.status
          ? err.message
          : "Can’t reach Nightshift. Check your connection and try again.",
      );
      setBusy(false);
    }
  }

  return (
    <form
      className="sign-in"
      method="post"
      onSubmit={submit}
      aria-label="Sign in"
      aria-busy={busy}
    >
      <label htmlFor="username">Username</label>
      <input
        id="username"
        name="username"
        autoComplete="username"
        autoCapitalize="none"
        spellCheck={false}
        defaultValue="nightshift"
        maxLength={128}
        required
        readOnly={busy}
      />
      <label htmlFor="password">Password</label>
      <div className="password-field">
        <input
          ref={password}
          id="password"
          name="password"
          type={visible ? "text" : "password"}
          autoComplete="current-password"
          spellCheck={false}
          autoCapitalize="none"
          maxLength={4096}
          required
          readOnly={busy}
          aria-describedby={error ? "auth-error" : undefined}
        />
        <button
          type="button"
          onClick={() => setVisible(!visible)}
          disabled={busy}
          aria-label={visible ? "Hide password" : "Show password"}
        >
          {visible ? <EyeOff /> : <Eye />}
        </button>
      </div>
      {error && (
        <p className="auth-error" id="auth-error" role="alert">
          {error}
        </p>
      )}
      <button className="primary auth-submit" disabled={busy} type="submit">
        {busy ? (
          <>
            <LoaderCircle className="spin" /> Signing in…
          </>
        ) : (
          "Sign in"
        )}
      </button>
      {demoLogin && (
        <button
          className="auth-demo"
          disabled={busy}
          type="button"
          onClick={signInDemo}
        >
          Demo sign-in (read-only)
        </button>
      )}
    </form>
  );
}

function App() {
  const [theme, setTheme] = useState(savedTheme);
  useLayoutEffect(() => {
    const dark = theme === "dark";
    if (dark) document.documentElement.dataset.theme = "dark";
    else delete document.documentElement.dataset.theme;
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute("content", dark ? "#12100e" : "#f4efe6");
  }, [theme]);

  function changeTheme(next) {
    setTheme(next);
    try {
      localStorage.setItem("nightshift-theme", next);
    } catch {
      // The in-memory preference still applies when storage is unavailable.
    }
  }

  const [session, setSession] = useState(null);
  const [message, setMessage] = useState("");
  const [pending, setPending] = useState("session");
  const [error, setError] = useState("");

  async function check(action) {
    const keepDemo = session?.demo_login;
    setPending(action);
    setError("");
    setSession(null);
    setMessage("");
    try {
      const data = await authRequest(action);
      setSession(
        action === "logout"
          ? { authenticated: false, auth_required: true, demo_login: Boolean(keepDemo) }
          : data,
      );
      setPending(null);
    } catch (err) {
      setError(
        err.status === 403
          ? err.message
          : "Check your connection and try again.",
      );
    }
  }
  useEffect(() => {
    check("session");
  }, []);

  if (session?.authenticated) {
    return (
      <Console
        theme={theme}
        isDemo={session.role === "demo"}
        onThemeChange={changeTheme}
        onSignOut={
          session.auth_required || session.via_cookie
            ? () => check("logout")
            : null
        }
        onExpired={() => {
          setSession((current) =>
            current === session
              ? {
                  authenticated: false,
                  auth_required: true,
                  demo_login: Boolean(current?.demo_login),
                }
              : current,
          );
          setMessage("Your session ended. Sign in again to continue.");
        }}
      />
    );
  }
  const signingOut = pending === "logout";
  return (
    <main className="auth-screen">
      <div className="auth-layout">
        <h1 className="brand">
          <BrandMark />
          Nightshift
        </h1>
        {error ? (
          <section className="auth-retry" role="alert">
            <h2>
              {signingOut
                ? "Couldn’t confirm sign-out"
                : "Can’t connect to Nightshift"}
            </h2>
            <p>{error}</p>
            <button onClick={() => check(pending)}>
              <RotateCcw />
              {signingOut ? "Retry sign out" : "Retry"}
            </button>
          </section>
        ) : pending ? (
          <p className="auth-progress" role="status">
            <LoaderCircle className="spin" />
            {signingOut ? "Signing out…" : "Checking session…"}
          </p>
        ) : (
          <SignIn
            message={message}
            demoLogin={Boolean(session?.demo_login)}
            onSignedIn={setSession}
          />
        )}
      </div>
    </main>
  );
}

const POLL_STALE_MS = 15000;

function StaleAge({ since }) {
  const [time, setTime] = useState(Date.now);
  useEffect(() => {
    const timer = setInterval(() => setTime(Date.now()), 5000);
    return () => clearInterval(timer);
  }, []);
  return (
    <> · Last update {Math.max(0, Math.floor((time - since) / 1000))}s ago</>
  );
}

function CopyReply({ text }) {
  const [feedback, setFeedback] = useState("");
  useEffect(() => {
    if (!feedback) return;
    const timer = setTimeout(() => setFeedback(""), 2500);
    return () => clearTimeout(timer);
  }, [feedback]);

  async function copy() {
    try {
      await navigator.clipboard.writeText(text);
      setFeedback("Copied");
    } catch {
      setFeedback("Select the text to copy");
    }
  }

  return (
    <button type="button" className="replay" onClick={copy} title="Copy reply">
      {feedback === "Copied" ? <Check /> : <Copy />}
      <span aria-live="polite">{feedback || "Copy"}</span>
    </button>
  );
}

function Console({ onExpired, onSignOut, theme, onThemeChange, isDemo }) {
  const latestSeqRef = useRef(0);
  const serverEpochRef = useRef(null);
  const retiredEpochsRef = useRef(new Set());
  const lastSuccessAtRef = useRef(0);
  const refreshRef = useRef(null);
  const snapshotRef = useRef(null);
  const addSubmittingRef = useRef(false);
  const [failed, setFailed] = useState(false);
  const [degraded, setDegraded] = useState(false);
  const [streamBlocked, setStreamBlocked] = useState(false);
  const [originError, setOriginError] = useState("");
  const [attempt, setAttempt] = useState(0);
  const [notice, setNotice] = useState("");
  const speech = useSpeaking();

  function acceptSnapshot(next, source = "action") {
    if (
      typeof next?.phase !== "string" ||
      !Array.isArray(next.services) ||
      !Array.isArray(next.transcript)
    )
      throw Error("Invalid console update.");
    const epoch = next.server_epoch ?? null;
    if (retiredEpochsRef.current.has(epoch)) return false;
    if (epoch !== serverEpochRef.current) {
      // An HTTP action can finish after a restart. Only the live stream
      // or a poll while disconnected can establish a different epoch.
      if (epoch === null || (source !== "ws" && source !== "poll"))
        return false;
      if (serverEpochRef.current !== null)
        retiredEpochsRef.current.add(serverEpochRef.current);
      serverEpochRef.current = epoch;
      latestSeqRef.current = 0;
    }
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
    const mutation = options?.method === "POST" || options?.method === "DELETE";
    let timedOut = false;
    const timeout = setTimeout(
      () => {
        timedOut = true;
        controller.abort();
      },
      mutation ? 32000 : 12000,
    );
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
      if (timedOut) {
        if (mutation && url !== "/api/transcribe") refreshRef.current?.();
        throw Error("Request timed out. Check the latest state.");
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
  const [langChoice, setLangChoice] = useState(savedBriefingLanguage);
  const lang = langChoice ?? supportedLanguage(room?.briefing?.lang) ?? "en-IN";
  function changeLanguage(next) {
    setLangChoice(next);
    try {
      localStorage.setItem(briefingLangKey, next);
    } catch {
      // Keep the selection for this session when storage is unavailable.
    }
  }
  const [adding, setAdding] = useState(false);
  const addTrigger = useRef(null);
  const restoreFocus = useRef(false);
  const [spoken, setSpoken] = useState(null);
  const [unread, setUnread] = useState(false);
  const followTranscript = useRef(true);
  const previousMessage = useRef(null);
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
  const fleet = room?.hosts?.length > 1;
  const resolved = phase === "recovered" && room?.last_resolved;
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
    (resolved?.name &&
      (fleet &&
      resolved.host_id &&
      !resolved.name.startsWith(`${resolved.host_id} · `)
        ? `${resolved.host_id} · ${resolved.name}`
        : resolved.name)) ||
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
  function jumpToLatest() {
    const transcript = transcriptRef.current;
    if (transcript) transcript.scrollTop = transcript.scrollHeight;
    followTranscript.current = true;
    setUnread(false);
  }
  useLayoutEffect(() => {
    if (!transcriptRef.current || !latest || followTranscript.current)
      jumpToLatest();
    else if (previousMessage.current !== latest.id) setUnread(true);
    previousMessage.current = latest?.id;
  }, [latest?.id, tab, phase]);
  const countdown = Boolean(
    room?.pending ||
    room?.durable?.tasks?.some(
      (t) => !TERMINAL_STATUSES.has(t.status) && t.wake_at > now,
    ) ||
    room?.monitors?.some((m) => m.paused && m.unpause_at > now),
  );
  useEffect(() => {
    if (!countdown) return;
    setNow(Date.now());
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [countdown]);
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
      staleTimer,
      deadline,
      failures = 0,
      alive = true,
      halted = false,
      wsActive = false,
      usingFallback = false,
      reconcileQueued = false,
      probe;
    function schedulePoll() {
      clearTimeout(pollTimer);
      if (!alive || halted || wsActive) return;
      pollTimer = setTimeout(probeState, 5000);
    }
    function probeState(reconcile = false) {
      if (!alive || halted || (wsActive && !reconcile)) return;
      if (probe) {
        if (reconcile) reconcileQueued = true;
        return;
      }
      probe = new AbortController();
      request("/api/state", { cache: "no-store" }, probe)
        .then((data) => {
          if (!alive || halted) return;
          if (wsActive) {
            if (reconcile) acceptSnapshot(data);
            return;
          }
          if (!acceptSnapshot(data, "poll")) {
            if (
              usingFallback &&
              retiredEpochsRef.current.has(data.server_epoch)
            )
              setOnline(false);
            return;
          }
          usingFallback = true;
          lastSuccessAtRef.current = Date.now();
          clearTimeout(staleTimer);
          staleTimer = setTimeout(() => {
            if (usingFallback && !wsActive) setOnline(false);
          }, POLL_STALE_MS);
          setDegraded(true);
          setFailed(false);
          setOnline(true);
          setOriginError("");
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
          if (usingFallback) setOnline(false);
        })
        .finally(() => {
          probe = null;
          if (reconcileQueued) {
            reconcileQueued = false;
            probeState(true);
          } else schedulePoll();
        });
    }
    function disconnect(event) {
      if (event?.code === 4401) {
        onExpired();
        return;
      }
      clearTimeout(deadline);
      // Failed upgrades often surface as 1006 even when GET /api/state works.
      if (
        (!wsActive && event?.code === 1006) ||
        [1008, 4403].includes(event?.code)
      )
        setStreamBlocked(true);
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
      try {
        socket = new WebSocket(
          (location.protocol === "https:" ? "wss://" : "ws://") +
            location.host +
            "/api/live",
        );
      } catch (error) {
        if (error.name === "SecurityError") setStreamBlocked(true);
        disconnect();
        return;
      }
      deadline = setTimeout(disconnect, 12000);
      socket.onmessage = (event) => {
        let accepted;
        try {
          accepted = acceptSnapshot(JSON.parse(event.data), "ws");
        } catch {
          disconnect();
          return;
        }
        if (!accepted) return;
        wsActive = true;
        usingFallback = false;
        lastSuccessAtRef.current = Date.now();
        clearTimeout(staleTimer);
        clearTimeout(deadline);
        clearTimeout(pollTimer);
        failures = 0;
        setDegraded(false);
        setStreamBlocked(false);
        setOriginError("");
        setFailed(false);
        setOnline(true);
      };
      socket.onclose = disconnect;
    }
    refreshRef.current = () => probeState(true);
    connect();
    return () => {
      alive = false;
      refreshRef.current = null;
      clearTimeout(retry);
      clearTimeout(deadline);
      clearTimeout(staleTimer);
      clearTimeout(pollTimer);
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
      playLine(latest);
    }
  }, [latest?.id, phase, muted, room?.live]);
  function playLine(line) {
    speak(
      line,
      room.live,
      warn,
      onExpired,
      () => snapshotRef.current?.pending?.id,
    );
  }

  function canMutate() {
    return (
      online &&
      !busy &&
      (!degraded || Date.now() - lastSuccessAtRef.current < POLL_STALE_MS) &&
      binding(room) === binding(snapshotRef.current)
    );
  }

  function applyReply(data, voice, explicit = false) {
    const snapshot = data.snapshot ?? (data.phase ? data : null);
    if (snapshot) acceptSnapshot(snapshot);
    if (!voice) return;
    // A heartbeat can supersede the snapshot without superseding its reply.
    const current = snapshotRef.current;
    if (
      current.phase !== "standby" ||
      (snapshot && snapshot.server_epoch !== current.server_epoch)
    )
      return;
    const returned = snapshot?.transcript.at(-1);
    const id = data.id ?? returned?.id;
    const latest = current.transcript.at(-1);
    const line =
      latest?.id === id
        ? latest
        : current.briefing?.id === id && !latest
          ? current.briefing
          : null;
    if (
      id &&
      line &&
      (line.speaker === "Nightshift" || line === current.briefing)
    )
      setSpoken({ line, explicit });
  }

  async function send(kind, value = "", voice = false) {
    if (!canMutate()) return false;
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
      applyReply(data, voice);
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
    if (
      phase === "standby" &&
      (spoken.explicit || !muted) &&
      (latest?.id ?? room.briefing?.id) === spoken.line.id
    ) {
      lastPlayed.current = spoken.line.id;
      playLine(spoken.line);
    }
    setSpoken(null);
  }, [spoken, phase, muted, room?.live]);

  async function sendMonitorPrompt(text, voice = false) {
    if (!canMutate()) return false;
    if (phase === "standby" && room.pending && text !== null) {
      const reply = normalizeReply(text);
      const decision = APPROVE_WORDS.has(reply)
        ? "approve"
        : DENY_WORDS.has(reply)
          ? "deny"
          : null;
      if (decision) return send(decision, "", voice);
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
      applyReply(data, voice, briefing);
      return true;
    } catch (e) {
      warn(e.message);
      return false;
    } finally {
      setBusy(false);
    }
  }
  async function addMonitor(spec) {
    if (!canMutate() || addSubmittingRef.current) return false;
    addSubmittingRef.current = true;
    setBusy(true);
    try {
      const data = await postJson(
        `/api/monitors?revision=${encodeURIComponent(room.revision)}`,
        spec,
      );
      if (data.snapshot) acceptSnapshot(data.snapshot);
      return true;
    } finally {
      addSubmittingRef.current = false;
      setBusy(false);
    }
  }
  async function monitorAction(id, action, duration_sec) {
    if (!canMutate() || id === snapshotRef.current.monitor?.active_monitor_id)
      return;
    if (
      action === "pause" &&
      duration_sec &&
      !snapshotRef.current.durable?.enabled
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
  const callClip = useVoice(room, send, warn, online, busy, request, active);
  const standby =
    liveMode && room.live && phase === "standby" && tab === "Chat";
  const standbyClip = useVoice(
    room,
    (_, text) => sendMonitorPrompt(text, true),
    warn,
    online,
    busy,
    request,
    standby,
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
      {liveMode && ringing && (
        <strong>
          <StatusDot phase={phase} />
          Incoming call · {subject} alert
        </strong>
      )}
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
      : "Ready";
  const conversation = (
    <div className="conversation">
      {liveMode && phase === "standby" && (
        <div className="briefing">
          <button
            title="Get a spoken status briefing"
            disabled={disabled || !!room.pending}
            onClick={() => sendMonitorPrompt(null, true)}
          >
            {busy ? <LoaderCircle className="spin" /> : <Headphones />}
            {busy ? "Working…" : "Briefing"}
          </button>
          <div role="group" aria-label="Briefing language">
            {briefingLanguages.map(([key, label]) => (
              <button
                key={key}
                lang={key === "hinglish" ? "hi-Latn" : key}
                aria-pressed={lang === key}
                disabled={busy || !!room.pending}
                onClick={() => changeLanguage(key)}
              >
                <span>{label}</span>
              </button>
            ))}
          </div>
        </div>
      )}
      <div
        ref={transcriptRef}
        className="transcript"
        onScroll={({ currentTarget: el }) => {
          followTranscript.current =
            el.scrollHeight - el.clientHeight - el.scrollTop <= 80;
          if (followTranscript.current) setUnread(false);
        }}
      >
        {liveMode && !room.transcript.length && phase === "standby" && (
          <div className="quiet">
            <h2 className="status-title" aria-live="polite">
              <StatusDot
                phase={phase}
                critical={hasCritical}
                waiting={!monitor?.online}
              />
              {quietTitle}
            </h2>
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
            style={liveMode ? { maxWidth: "min(85%, 68ch)" } : undefined}
          >
            <span aria-live="polite">
              {liveMode ? (
                <span className="sr-only">{line.speaker}: </span>
              ) : (
                <strong>{line.speaker}</strong>
              )}
              {line.text}
            </span>
            {line.speaker === "Nightshift" && (
              <div className="line-actions flex flex-wrap items-center">
                {(!liveMode || room.live) && (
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
                      playLine(line);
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
                <CopyReply text={line.text} />
              </div>
            )}
          </div>
        ))}
      </div>
      {unread && (
        <button type="button" className="jump-latest" onClick={jumpToLatest}>
          Jump to latest ↓
        </button>
      )}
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
                transcribing: "Transcribing…",
                dispatching: "Sending…",
                listening:
                  room.pending && speech
                    ? "Reply after the prompt"
                    : speech
                      ? "Listening · speak to interrupt"
                      : "Listening",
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
          <b className="dot block" aria-hidden="true" />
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
          {room.live && (active || standby) && (
            <button
              type="button"
              disabled={busy || clip.loading || !online || clip.automatic}
              className={clip.recording ? "recording" : ""}
              aria-label={
                clip.recording ? "Send voice message" : "Record voice message"
              }
              title={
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
                      : "Ask Nightshift…"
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
            aria-label={busy ? "Working…" : "Send"}
            title="Send message"
            className="send"
            disabled={disabled || !input.trim()}
          >
            {busy ? <Working /> : <Send />}
          </button>
          {active && (
            <button
              type="button"
              className="end"
              disabled={!online || busy}
              aria-label="End call"
              title="End call"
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
          {isDemo && (
            <span className="mode" title="Demo sessions are read-only">
              Demo · Read-only
            </span>
          )}
          <div
            className={
              "ml-auto connection " +
              (online ? (degraded ? "confirm" : "safe") : "block")
            }
            title={
              degraded
                ? "Live updates unavailable. Checking for updates over HTTP."
                : undefined
            }
          >
            <b className="dot" aria-hidden="true" />
            {online ? (degraded ? "Polling" : "Connected") : "Reconnecting"}
            {degraded &&
              online &&
              streamBlocked &&
              " · Live stream blocked (check origin/auth)"}
            {!online && lastSuccessAtRef.current > 0 && (
              <StaleAge since={lastSuccessAtRef.current} />
            )}
          </div>
          {liveMode && sound}
          <ThemeToggle theme={theme} onChange={onThemeChange} />
          {onSignOut && (
            <button
              className="sign-out"
              onClick={onSignOut}
              aria-label="Sign out"
              title="Sign out"
            >
              <LogOut />
              <span>Sign out</span>
            </button>
          )}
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
                  {label === "Monitors" && busy ? <Working /> : <Icon />}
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
                      room.durable?.tasks?.some(
                        (t) => !TERMINAL_STATUSES.has(t.status),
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
              fleet={fleet}
              pending={room.pending}
              send={send}
              disabled={disabled}
              now={now}
            />
            {!ringing && phase !== "standby" && (
              <div className="call-status">
                <StatusDot phase={phase} />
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
                      {adding && (
                        <AddMonitor
                          busy={busy}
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
                        onAdd={() => setAdding(true)}
                        addTrigger={addTrigger}
                        live={room.live}
                        onChat={() => setTab("Chat")}
                        activeId={monitor.active_monitor_id}
                        activeHostId={room.incident_host_id}
                        fleet={fleet}
                        busy={busy}
                        canSnooze={room.durable?.enabled}
                        durableOnline={room.durable?.online}
                        disabled={
                          disabled || !room.live || !!room.pending || ringing
                        }
                      />
                    </>
                  ) : (
                    <div className="activity-grid">
                      <div className="activity-col">
                        <Gate room={room} />
                        <Detective
                          incidentId={room.incident_id}
                          report={room.durable?.detective}
                        />
                      </div>
                      <div className="activity-col">
                        <DurableWorkflows durable={room.durable} now={now} />
                        <Audit room={room} />
                      </div>
                    </div>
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
                  Choose a simulated incident to practice handling a call.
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
                  <h2 className="status-title" aria-live="polite">
                    <StatusDot
                      phase={phase}
                      waiting={busy && phase === "standby"}
                    />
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

                <Audit room={room} />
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
