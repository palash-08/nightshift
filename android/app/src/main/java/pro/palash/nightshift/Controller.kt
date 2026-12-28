package pro.palash.nightshift

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

data class HostProcess(val name: String, val cpu: Double, val memMb: Double)

data class HostStat(
    val id: String,
    val online: Boolean,
    val lastSeenMs: Long?,
    val baseProbe: Boolean,
    val managed: Boolean,
    val detail: String?,
    val cpuPct: Double?,
    val memPct: Double?,
    val memGb: Double?,
    val totalGb: Double?,
    val diskPct: Double?,
    val load1: Double?,
    val load5: Double?,
    val topCpu: List<HostProcess>,
    val topMem: List<HostProcess>,
    val metricsAvailable: Boolean = true,
)

data class DurableTask(
    val id: String,
    val kind: String,
    val label: String,
    val status: String,
    val wakeAt: Long?,
    val targetId: String?,
) {
    val active get() = status.lowercase() !in setOf("terminal", "completed", "cancelled", "canceled", "failed", "aborted")
}

data class Detective(
    val incidentId: String,
    val brief: String,
    val action: String,
    val confidence: Double?,
    val at: Long?,
    val source: String,
)

data class Durable(
    val enabled: Boolean,
    val online: Boolean,
    val tasks: List<DurableTask>,
    val detective: Detective?,
)

data class Reminder(val id: String, val message: String, val incidentId: String, val at: Long?)
data class Briefing(
    val id: String,
    val text: String,
    val lang: String,
    val at: Long?,
    val spoken: String? = null,
    val approvalId: String? = null,
    val approvalExpires: Double? = null,
)
data class LastResolved(val name: String, val hostId: String? = null)

data class Room(
    val revision: String,
    val phase: String,
    val live: Boolean,
    val services: List<Service>,
    val pending: Approval?,
    val transcript: List<Line>,
    val monitor: Boolean,
    val triage: String?,
    val repair: String? = null,
    val decision: Decision? = null,
    val audit: List<AuditEntry> = emptyList(),
    val policy: String? = null,
    val agentOnline: Boolean = true,
    val agentDetail: String? = null,
    val activeMonitorId: String? = null,
    val incidentHostId: String? = null,
    val serverEpoch: String? = null,
    val monitorSuccesses: Int = 0,
    val anyHostOnline: Boolean = true,
    val hosts: List<HostStat> = emptyList(),
    val durable: Durable? = null,
    val reminder: Reminder? = null,
    val briefing: Briefing? = null,
    val snapshotSeq: Long = 0,
    val incidentId: String? = null,
    val lastResolved: LastResolved? = null,
) {
    val canChat get() = phase == "active" || (monitor && phase != "ringing")
    val supportsVoice get() = live && canChat
    fun olderThan(current: Room?) =
        snapshotSeq > 0 && serverEpoch == current?.serverEpoch && snapshotSeq < (current?.snapshotSeq ?: 0)
    val failingService get() = if (activeMonitorId != null) {
        services.firstOrNull {
            it.id == activeMonitorId && (incidentHostId == null || it.hostId == incidentHostId)
        }
    } else {
        services.firstOrNull { !it.paused && it.status == "critical" && (incidentHostId == null || it.hostId == incidentHostId) }
            ?: services.firstOrNull { !it.paused && it.status == "critical" }
    }
    val alertTitle get() = failingService?.name
        ?: incidentHostId?.let { host -> hosts.firstOrNull { it.id == host }?.id }
        ?: hosts.firstOrNull { !it.online }?.id
        ?: hosts.singleOrNull()?.id ?: "Nightshift alert"
    val resolvedTitle get() = lastResolved?.let { resolved ->
        if (resolved.hostId != null && hosts.size > 1 && !resolved.name.startsWith("${resolved.hostId} · ")) {
            "${resolved.hostId} · ${resolved.name}"
        } else {
            resolved.name
        }
    }
}

data class Decision(
    val tier: String,
    val source: String,
    val probabilities: Map<String, Double>,
    val action: String? = null,
    val outcome: String? = null,
    val latencyMs: Int? = null,
)

data class AuditEntry(
    val message: String,
    val tier: String,
    val at: Long,
)

data class Service(
    val name: String,
    val status: String,
    val detail: String,
    val id: String? = null,
    val kind: String? = null,
    val target: String? = null,
    val interval: Int? = null,
    val paused: Boolean = false,
    val hostId: String = "default",
    val resumeAt: Long? = null,
    val threshold: Double? = null,
    val mount: String? = null,
) {
    val monitorKey get() = id?.let { "$hostId:$it" }
}

data class PromptResult(
    val reply: String,
    val snapshot: Room,
    val id: String? = null,
    val lang: String? = null,
)

data class Approval(
    val id: String,
    val label: String,
    val expires: Double,
)

data class Line(
    val id: String,
    val speaker: String,
    val text: String,
    val spoken: String? = null,
    val approvalId: String? = null,
    val approvalExpires: Double? = null,
)

internal class MonitorRejected(val detail: String, val code: Int = 0) : IOException(detail)
internal class SpeechUnavailable(val detail: String, val code: Int = 0) : IOException(detail)

private val APPROVE_PHRASES = setOf(
    "approve", "confirm", "yes", "yes approve",
    "haan", "haan kar de", "haan restart kar de",
    "हाँ", "हां", "हाँ कर दे", "हाँ restart कर दे", "हां restart कर दे",
)
private val DENY_PHRASES = setOf(
    "deny", "no", "cancel", "stop", "nahi", "नहीं", "नही",
)
private val REPLY_PUNCT = Regex("[.,!?;:'\"“”‘’()\\[\\]{}।]+")
private val REPLY_SPACE = Regex("\\s+")

internal fun pendingReplyKind(text: String): String? {
    val phrase = text.lowercase()
        .replace(REPLY_PUNCT, " ")
        .replace(REPLY_SPACE, " ")
        .trim()
    return when (phrase) {
        in APPROVE_PHRASES -> "approve"
        in DENY_PHRASES -> "deny"
        else -> null
    }
}

class Controller(url: String, password: String, private val onExpired: (Controller) -> Unit = {}) {
    private val expired = AtomicBoolean()
    val isExpired get() = expired.get()

    private fun expire() {
        if (expired.compareAndSet(false, true)) onExpired(this)
    }

    private val origin = originOf(url)
    private val authorization =
        if (password.isEmpty()) null else Credentials.basic("nightshift", password)
    private val client =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(25, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    private val watchClient =
        client.newBuilder()
            .pingInterval(WATCH_PING_SECONDS, TimeUnit.SECONDS)
            .build()
    private val outstanding = ConcurrentHashMap.newKeySet<okhttp3.Call>()
    private val watches = ConcurrentHashMap.newKeySet<Watch>()
    @Volatile private var closed = false

    fun state(): Room = parseRoom(get("/api/state"))

    fun watch(onRoom: (Room) -> Unit, onClosed: () -> Unit, onAuthSuspect: () -> Unit = {}): () -> Unit {
        if (closed || isExpired) return {}
        val handle = Watch()
        val cancel: () -> Unit = {
            watches.remove(handle)
            handle.cancel()
        }
        val finish = {
            if (handle.ended.compareAndSet(false, true)) {
                watches.remove(handle)
                if (handle.authSuspect.get()) onAuthSuspect()
                onClosed()
            }
        }
        watches.add(handle)
        if (closed) {
            cancel()
            return {}
        }
        val listener =
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (handle.ended.get() || isExpired || text.length > maxJsonBytes) return
                    val room =
                        try {
                            parseRoom(text)
                        } catch (_: Exception) {
                            return
                        }
                    if (!handle.ended.get()) onRoom(room)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (!handle.ended.get() && code in setOf(4001, 4401)) expire()
                    else if (!handle.ended.get() && code == 1008) handle.authSuspect.set(true)
                    if (!handle.ended.get()) webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!handle.ended.get() && code in setOf(4001, 4401)) expire()
                    else if (!handle.ended.get() && code == 1008) handle.authSuspect.set(true)
                    finish()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!handle.ended.get() && response?.code == 401) expire()
                    else if (!handle.ended.get() && response?.code == 403) handle.authSuspect.set(true)
                    finish()
                }
            }
        val socket = watchClient.newWebSocket(request("/api/live").get().build(), listener)
        handle.socket.set(socket)
        if (closed || handle.ended.get()) {
            cancel()
            return {}
        }
        return cancel
    }

    fun event(room: Room, kind: String, value: String = ""): Room {
        val body =
            JSONObject()
                .put("revision", room.revision)
                .put("kind", kind)
                .put("value", value)
                .put("approval", room.pending?.id ?: JSONObject.NULL)
                .toString()
                .toByteArray(Charsets.UTF_8)
        return parseRoom(post("/api/events", JSON, body))
    }

    private fun promptResult(raw: String): PromptResult {
        val json = JSONObject(raw)
        return PromptResult(
            reply = json.optString("reply", ""),
            snapshot = parseRoom(json.getJSONObject("snapshot").toString()),
            id = json.stringOrNull("id"),
            lang = json.stringOrNull("lang"),
        )
    }

    private fun postPrompt(path: String, body: JSONObject) =
        promptResult(post(path, JSON, body.toString().toByteArray(Charsets.UTF_8)))

    fun promptMonitor(room: Room, text: String): PromptResult =
        postPrompt("/api/monitors/prompt", JSONObject().put("text", text).put("revision", room.revision))

    fun addMonitor(
        name: String, kind: String, target: String, interval: Int,
        threshold: Double? = null, mount: String? = null, revision: String,
    ): PromptResult = postPrompt(
        "/api/monitors?revision=${encodeQuery(revision)}",
        JSONObject().put("name", name).put("kind", kind).put("target", target)
            .put("interval", interval).put("threshold", threshold).put("mount", mount),
    )

    fun pauseMonitor(id: String, revision: String, durationSec: Int): PromptResult {
        val encoded = encodePath(id)
        return postPrompt(
            "/api/monitors/$encoded/pause",
            JSONObject().put("revision", revision).put("duration_sec", durationSec),
        )
    }

    fun briefing(lang: String): PromptResult =
        postPrompt("/api/briefing", JSONObject().put("lang", lang))

    fun monitorAction(room: Room, id: String, action: String): PromptResult {
        val encoded = encodePath(id)
        val raw =
            if (action == "remove") {
                val rev = encodeQuery(room.revision)
                execute(request("/api/monitors/$encoded?revision=$rev").delete().build()).toString(Charsets.UTF_8)
            } else {
                val body = JSONObject().put("revision", room.revision).toString().toByteArray(Charsets.UTF_8)
                post("/api/monitors/$encoded/$action", JSON, body)
            }
        return promptResult(raw)
    }

    fun transcribe(audio: ByteArray, wav: Boolean = false): String {
        val json = JSONObject(post("/api/transcribe", if (wav) WAV else MP4, audio))
        return json.getString("text")
    }

    // Stop cancels just this download, leaving the live socket and any pending action alone.
    suspend fun speech(id: String): ByteArray = suspendCancellableCoroutine { result ->
        check(!closed && !isExpired)
        val call = client.newCall(request("/api/speech/${encodePath(id)}").get().build())
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                result.resumeWith(runCatching {
                    response.use {
                        if (it.code == 401) expire()
                        if (!it.isSuccessful) {
                            val detail = if (it.code in DETAIL_STATUSES) parseErrorDetail(it) else null
                            if (it.code == 404 || it.code == 409) {
                                val useful = detail?.takeIf { text ->
                                    !(it.code == 404 && text.equals("Not Found", ignoreCase = true))
                                }
                                throw SpeechUnavailable(
                                    useful ?: "That reply is no longer current. Check the latest message.",
                                    it.code,
                                )
                            }
                            if (!detail.isNullOrEmpty()) throw MonitorRejected(detail, it.code)
                            throw IOException("HTTP ${it.code}")
                        }
                        readBounded(it, maxAudioBytes)
                    }
                })
            }
        })
    }

    fun close() {
        if (closed) return
        closed = true
        // ConcurrentHashMap iterators are weakly consistent; draining off main thread avoids
        // Kotlin's toList() single-element race and Android NetworkOnMainThreadException.
        Thread({
            watches.forEach { ws ->
                watches.remove(ws)
                runCatching { ws.cancel() }
            }
            outstanding.forEach { call ->
                runCatching { call.cancel() }
            }
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.connectionPool.evictAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
        }, "nightshift-close").apply {
            isDaemon = true
            start()
        }
    }

    private fun get(path: String): String = execute(request(path).get().build()).toString(Charsets.UTF_8)

    private fun post(path: String, type: MediaType, body: ByteArray): String =
        execute(
            request(path)
                .post(oneShot(body, type))
                .header("Content-Type", type.toString())
                .build(),
        ).toString(Charsets.UTF_8)

    private fun request(path: String): Request.Builder {
        val builder = Request.Builder().url(origin + path)
        if (authorization != null) builder.header("Authorization", authorization)
        return builder
    }

    private fun execute(request: Request, limit: Long = maxJsonBytes): ByteArray {
        if (isExpired) throw IOException("HTTP 401")
        if (closed) throw IOException("Controller is closed")
        val call = client.newCall(request)
        outstanding.add(call)
        try {
            if (closed) {
                call.cancel()
                throw IOException("Controller is closed")
            }
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 401) expire()
                    val path = request.url.encodedPath
                    val detailedEndpoint = path == "/api/monitors" || path.startsWith("/api/monitors/") ||
                        path == "/api/events" || path == "/api/transcribe" ||
                        path == "/api/briefing" || path.startsWith("/api/speech/")
                    if (detailedEndpoint && response.code in DETAIL_STATUSES) {
                        val detail = parseErrorDetail(response)
                        if (!detail.isNullOrEmpty()) throw MonitorRejected(detail, response.code)
                    }
                    throw IOException("HTTP ${response.code}")
                }
                return readBounded(response, limit)
            }
        } finally {
            outstanding.remove(call)
        }
    }

    private fun readBounded(response: Response, limit: Long): ByteArray {
        val payload = response.body ?: throw IOException("Empty response")
        // Bound the decoded stream even for chunked or compressed responses.
        val source = payload.source()
        if (payload.contentLength() > limit || source.request(limit + 1)) {
            throw IOException("Response too large")
        }
        return source.readByteArray()
    }

    private class Watch {
        val ended = AtomicBoolean(false)
        val authSuspect = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>()

        fun cancel() {
            ended.set(true)
            val ws = socket.getAndSet(null) ?: return
            Thread({ runCatching { ws.cancel() } }, "nightshift-ws-cancel").apply {
                isDaemon = true
                start()
            }
        }
    }

    companion object {
        private const val WATCH_PING_SECONDS = 25L
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val maxJsonBytes = 512L * 1024
        private const val maxAudioBytes = 8L * 1024 * 1024
        private val WAV = "audio/wav".toMediaType()
        private val MP4 = "audio/mp4".toMediaType()
        private val LOCAL_HTTP = setOf("localhost", "127.0.0.1", "10.0.2.2")
        private val DETAIL_STATUSES = setOf(400, 403, 409, 413, 422, 429, 502)

        private fun encodeQuery(value: String): String = URLEncoder.encode(value, "UTF-8")

        private fun encodePath(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private fun oneShot(bytes: ByteArray, type: MediaType): RequestBody =
            object : RequestBody() {
                override fun contentType(): MediaType = type

                override fun contentLength(): Long = bytes.size.toLong()

                override fun isOneShot(): Boolean = true

                override fun writeTo(sink: BufferedSink) {
                    sink.write(bytes)
                }
            }

        internal fun originOf(url: String): String {
            val uri =
                try {
                    URI(url)
                } catch (e: Exception) {
                    throw IllegalArgumentException("Invalid controller URL", e)
                }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            if (scheme == null || host.isNullOrEmpty()) {
                throw IllegalArgumentException("Controller URL must be an origin")
            }
            if (uri.userInfo != null) {
                throw IllegalArgumentException("Controller URL must not include credentials")
            }
            if (uri.rawQuery != null) {
                throw IllegalArgumentException("Controller URL must not include a query")
            }
            if (uri.rawFragment != null) {
                throw IllegalArgumentException("Controller URL must not include a fragment")
            }
            val path = uri.path
            if (!path.isNullOrEmpty() && path != "/") {
                throw IllegalArgumentException("Controller URL must not include a path")
            }
            val localHttp = scheme == "http" && host in LOCAL_HTTP
            if (scheme != "https" && !localHttp) {
                throw IllegalArgumentException("Controller URL must be HTTPS, or HTTP on localhost")
            }
            val port = uri.port
            return if (port == -1) "$scheme://$host" else "$scheme://$host:$port"
        }

        internal fun parseRoom(raw: String): Room {
            val json = JSONObject(raw)
            val dynamic = parseDynamicMonitors(json.optJSONArray("monitors"))
            val services = parseServices(json.getJSONArray("services"), dynamic)
            val monitorObj = json.optJSONObject("monitor")
            val scenario = json.stringOrNull("scenario")
            val activeMonitorId =
                monitorObj?.stringOrNull("active_monitor_id")
                    ?: scenario?.takeIf { it.startsWith("monitor:") }?.removePrefix("monitor:")
            val hosts = json.optJSONArray("hosts")?.objects()?.map { parseHost(it, monitorObj) }
                ?: listOfNotNull(json.optJSONObject("host")?.let { parseHost(it, monitorObj) })
            val agentOnline = monitorObj?.optBoolean("online", true) ?: true
            val anyHostOnline = monitorObj?.let {
                if (it.has("any_host_online") && !it.isNull("any_host_online")) {
                    it.optBoolean("any_host_online", agentOnline)
                } else if (hosts.isNotEmpty()) {
                    hosts.any { host -> host.online }
                } else {
                    agentOnline
                }
            } ?: (hosts.isEmpty() || hosts.any { it.online })
            return Room(
                revision = json.getString("revision"),
                incidentId = json.stringOrNull("incident_id")?.takeIf(String::isNotBlank),
                serverEpoch = json.stringOrNull("server_epoch")?.takeIf(String::isNotBlank),
                snapshotSeq = json.optLong("snapshot_seq", 0L),
                phase = json.getString("phase"),
                live = json.getBoolean("live"),
                services = services,
                pending = parsePending(json),
                transcript = parseTranscript(json.getJSONArray("transcript")),
                monitor = parseMonitor(json),
                triage = if (!json.has("triage") || json.isNull("triage")) null else json.getString("triage"),
                repair = if (json.isNull("repair")) null else json.getString("repair"),
                decision = parseDecision(json),
                audit = parseAudit(json),
                policy = parsePolicy(json),
                agentOnline = agentOnline,
                agentDetail = monitorObj?.stringOrNull("detail"),
                activeMonitorId = activeMonitorId,
                incidentHostId = json.stringOrNull("incident_host_id")?.takeIf(String::isNotBlank),
                monitorSuccesses = monitorObj?.optInt("successes", 0) ?: 0,
                anyHostOnline = anyHostOnline,
                hosts = hosts,
                durable = json.optJSONObject("durable")?.let(::parseDurable),
                reminder = json.optJSONObject("reminder")?.let {
                    Reminder(it.optString("id"), it.optString("message"), it.optString("incident_id"), it.longOrNull("at"))
                },
                briefing = json.optJSONObject("briefing")?.let {
                    Briefing(
                        id = it.optString("id"),
                        text = it.optString("text"),
                        lang = it.optString("lang"),
                        at = it.longOrNull("at"),
                        spoken = it.stringOrNull("spoken")?.takeIf(String::isNotBlank),
                        approvalId = it.stringOrNull("approval_id")?.takeIf(String::isNotBlank),
                        approvalExpires = it.number("approval_expires"),
                    )
                },
                lastResolved = json.optJSONObject("last_resolved")?.let {
                    val name = it.stringOrNull("name")?.takeIf(String::isNotBlank) ?: return@let null
                    LastResolved(name = name, hostId = it.stringOrNull("host_id")?.takeIf(String::isNotBlank))
                },
            )
        }

        private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

        private fun JSONObject.number(key: String) = optDouble(key).takeIf { it.isFinite() }

        private fun parseHost(obj: JSONObject, monitor: JSONObject?): HostStat {
            fun processes(key: String) = obj.optJSONArray(key)?.objects().orEmpty().mapNotNull {
                val name = it.stringOrNull("name") ?: return@mapNotNull null
                HostProcess(name, it.optDouble("cpu", 0.0), it.optDouble("mem_mb", 0.0))
            }
            return HostStat(
                id = obj.stringOrNull("id")?.takeIf(String::isNotBlank) ?: "Host",
                online = obj.optBoolean("online", monitor?.optBoolean("online", true) ?: true),
                lastSeenMs = obj.longOrNull("last_seen_ms"),
                baseProbe = obj.optBoolean("base_probe", monitor?.optBoolean("base_probe") ?: false),
                managed = obj.optBoolean("managed", monitor?.optBoolean("managed") ?: false),
                detail = obj.stringOrNull("detail") ?: monitor?.stringOrNull("detail"),
                metricsAvailable = obj.optBoolean("metrics_available", true),
                cpuPct = obj.number("cpu_pct"),
                memPct = obj.number("mem_pct"),
                memGb = obj.number("mem_gb"),
                totalGb = obj.number("total_gb"),
                diskPct = obj.number("disk_pct"),
                load1 = obj.number("load_1"),
                load5 = obj.number("load_5"),
                topCpu = processes("top_cpu"),
                topMem = processes("top_mem"),
            )
        }

        private fun parseDurable(obj: JSONObject) = Durable(
            enabled = obj.optBoolean("enabled"),
            online = obj.optBoolean("online"),
            tasks = obj.optJSONArray("tasks")?.objects().orEmpty().map {
                DurableTask(
                    it.optString("id"), it.optString("kind"), it.optString("label"),
                    it.optString("status"), it.longOrNull("wake_at"), it.stringOrNull("target_id"),
                )
            },
            detective = obj.optJSONObject("detective")?.let {
                Detective(
                    it.optString("incident_id"), it.optString("brief"), it.optString("action"),
                    it.number("confidence"), it.longOrNull("at"), it.optString("source"),
                )
            },
        )

        private fun parseMonitor(json: JSONObject): Boolean {
            if (!json.has("monitor") || json.isNull("monitor")) return false
            return json.optJSONObject("monitor") != null || json.optBoolean("monitor", false)
        }

        private fun parsePolicy(json: JSONObject): String? {
            val monitor = json.optJSONObject("monitor") ?: return null
            return monitor.stringOrNull("policy")?.takeIf { it.isNotBlank() }
        }

        private fun parseErrorDetail(response: Response): String? = runCatching {
            val raw = JSONObject(response.peekBody(8192).string())
            when (val detail = raw.opt("detail")) {
                is String -> detail.trim().take(300)
                is JSONArray -> (0 until detail.length()).mapNotNull { i ->
                    when (val item = detail.opt(i)) {
                        is String -> item.trim().takeIf(String::isNotEmpty)
                        is JSONObject -> item.stringOrNull("msg")?.trim()?.takeIf(String::isNotEmpty)
                        else -> null
                    }
                }.distinct().joinToString("; ").trim().take(300)
                else -> null
            }
        }.getOrNull()?.takeIf(String::isNotEmpty)

        private fun parseDecision(json: JSONObject): Decision? {
            val item = json.optJSONObject("decision") ?: return null
            val tier = item.stringOrNull("tier")?.takeIf { it.isNotBlank() } ?: return null
            val source = item.stringOrNull("source")?.takeIf { it.isNotBlank() } ?: return null
            return Decision(
                tier = tier,
                source = source,
                probabilities = parseProbabilities(item),
                action = item.stringOrNull("action")?.takeIf { it.isNotBlank() },
                outcome = item.stringOrNull("outcome")?.takeIf { it.isNotBlank() }?.lowercase(),
                latencyMs = item.intOrNull("latency_ms"),
            )
        }

        private fun parseProbabilities(decision: JSONObject): Map<String, Double> {
            val probs = decision.optJSONObject("probabilities") ?: return emptyMap()
            val result = linkedMapOf<String, Double>()
            val keys = probs.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (probs.isNull(key)) continue
                val value = (probs.opt(key) as? Number)?.toDouble() ?: continue
                if (value.isFinite() && value in 0.0..1.0) {
                    result[key] = value
                }
            }
            return result
        }

        private fun parseAudit(json: JSONObject): List<AuditEntry> {
            val array = json.optJSONArray("audit") ?: return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val message = item.stringOrNull("message") ?: return@mapNotNull null
                val tier = item.stringOrNull("tier") ?: return@mapNotNull null
                val at = item.longOrNull("at") ?: return@mapNotNull null
                AuditEntry(message = message, tier = tier, at = at)
            }
        }

        private fun JSONObject.stringOrNull(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return opt(key) as? String
        }

        private fun JSONObject.longOrNull(key: String): Long? {
            if (!has(key) || isNull(key)) return null
            return when (val value = opt(key)) {
                is Long -> value
                is Int -> value.toLong()
                is Short -> value.toLong()
                is Byte -> value.toLong()
                else -> null
            }
        }

        private fun JSONObject.intOrNull(key: String): Int? {
            if (!has(key) || isNull(key)) return null
            val value = (opt(key) as? Number)?.toDouble() ?: return null
            return value.takeIf { it.isFinite() && it >= 0.0 && it <= Int.MAX_VALUE }?.roundToInt()
        }

        private fun parsePending(json: JSONObject): Approval? {
            val pending = json.optJSONObject("pending") ?: return null
            return Approval(
                id = pending.getString("id"),
                label = pending.getString("label"),
                expires = pending.getDouble("expires"),
            )
        }

        private fun parseDynamicMonitors(array: JSONArray?): Map<String, JSONObject> {
            if (array == null) return emptyMap()
            val map = linkedMapOf<String, JSONObject>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.stringOrNull("id") ?: continue
                val hostId = item.stringOrNull("host_id")?.takeIf(String::isNotBlank) ?: "default"
                map["$hostId:$id"] = item
            }
            return map
        }

        private fun parseServices(array: JSONArray, dynamic: Map<String, JSONObject>): List<Service> =
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                val id = item.stringOrNull("id")
                val hostId = item.stringOrNull("host_id")?.takeIf(String::isNotBlank) ?: "default"
                val meta = id?.let { dynamic["$hostId:$it"] }
                Service(
                    name = item.getString("name"),
                    status = item.getString("status"),
                    detail = item.getString("detail"),
                    id = id,
                    kind = meta?.stringOrNull("kind"),
                    target = meta?.stringOrNull("target"),
                    interval = meta?.optInt("interval", 0)?.takeIf { it > 0 },
                    paused = meta?.optBoolean("paused", false) ?: false,
                    hostId = hostId,
                    resumeAt = meta?.longOrNull("unpause_at"),
                    threshold = meta?.number("threshold"),
                    mount = meta?.stringOrNull("mount")?.takeIf(String::isNotBlank),
                )
            }

        private fun parseTranscript(array: JSONArray): List<Line> =
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                Line(
                    id = item.getString("id"),
                    speaker = item.getString("speaker"),
                    text = item.getString("text"),
                    spoken = item.stringOrNull("spoken")?.takeIf(String::isNotBlank),
                    approvalId = item.stringOrNull("approval_id")?.takeIf(String::isNotBlank),
                    approvalExpires = item.number("approval_expires"),
                )
            }
    }
}
