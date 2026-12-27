package pro.palash.nightshift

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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
)

data class Decision(
    val tier: String,
    val source: String,
    val probabilities: Map<String, Double>,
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
    val paused: Boolean = false,
)

data class PromptResult(
    val reply: String,
    val snapshot: Room,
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
)

class Controller(url: String, password: String) {
    private val origin = originOf(url)
    private val authorization =
        if (password.isEmpty()) null else Credentials.basic("nightshift", password)
    private val client =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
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

    fun watch(onRoom: (Room) -> Unit, onClosed: () -> Unit): () -> Unit {
        if (closed) return {}
        val handle = Watch()
        val cancel: () -> Unit = {
            watches.remove(handle)
            handle.cancel()
        }
        val finish = {
            if (handle.ended.compareAndSet(false, true)) {
                watches.remove(handle)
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
                    if (handle.ended.get()) return
                    val room =
                        try {
                            parseRoom(text)
                        } catch (_: Exception) {
                            return
                        }
                    if (!handle.ended.get()) onRoom(room)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (!handle.ended.get()) webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    finish()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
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

    fun promptMonitor(room: Room, text: String): PromptResult {
        val body =
            JSONObject()
                .put("text", text)
                .put("revision", room.revision)
                .toString()
                .toByteArray(Charsets.UTF_8)
        val json = JSONObject(post("/api/monitors/prompt", JSON, body))
        return PromptResult(
            reply = json.optString("reply", ""),
            snapshot = parseRoom(json.getJSONObject("snapshot").toString()),
        )
    }

    fun monitorAction(room: Room, id: String, action: String): PromptResult {
        val encoded = java.net.URLEncoder.encode(id, "UTF-8")
        val raw =
            if (action == "remove") {
                val rev = java.net.URLEncoder.encode(room.revision, "UTF-8")
                execute(request("/api/monitors/$encoded?revision=$rev").delete().build()).toString(Charsets.UTF_8)
            } else {
                val body = JSONObject().put("revision", room.revision).toString().toByteArray(Charsets.UTF_8)
                post("/api/monitors/$encoded/$action", JSON, body)
            }
        val json = JSONObject(raw)
        return PromptResult(
            reply = json.optString("reply", ""),
            snapshot = parseRoom(json.getJSONObject("snapshot").toString()),
        )
    }

    fun transcribe(audio: ByteArray): String {
        val json = JSONObject(post("/api/transcribe", MP4, audio))
        return json.getString("text")
    }

    fun speech(id: String): ByteArray = getBytes("/api/speech/$id")

    fun close() {
        closed = true
        watches.toList().forEach { it.cancel() }
        watches.clear()
        outstanding.forEach { it.cancel() }
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun get(path: String): String = execute(request(path).get().build()).toString(Charsets.UTF_8)

    private fun getBytes(path: String): ByteArray = execute(request(path).get().build())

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

    private fun execute(request: Request): ByteArray {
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
                    throw IOException("HTTP ${response.code}")
                }
                val payload = response.body ?: throw IOException("Empty response")
                return payload.bytes()
            }
        } finally {
            outstanding.remove(call)
        }
    }

    private class Watch {
        val ended = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>()

        fun cancel() {
            ended.set(true)
            socket.getAndSet(null)?.cancel()
        }
    }

    companion object {
        private const val WATCH_PING_SECONDS = 25L
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val MP4 = "audio/mp4".toMediaType()
        private val LOCAL_HTTP = setOf("localhost", "127.0.0.1", "10.0.2.2")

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
            return Room(
                revision = json.getString("revision"),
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
            )
        }

        private fun parseMonitor(json: JSONObject): Boolean {
            if (!json.has("monitor") || json.isNull("monitor")) return false
            return json.optJSONObject("monitor") != null || json.optBoolean("monitor", false)
        }

        private fun parsePolicy(json: JSONObject): String? {
            val monitor = json.optJSONObject("monitor") ?: return null
            return monitor.stringOrNull("policy")?.takeIf { it.isNotBlank() }
        }

        private fun parseDecision(json: JSONObject): Decision? {
            val item = json.optJSONObject("decision") ?: return null
            val tier = item.stringOrNull("tier")?.takeIf { it.isNotBlank() } ?: return null
            val source = item.stringOrNull("source")?.takeIf { it.isNotBlank() } ?: return null
            return Decision(
                tier = tier,
                source = source,
                probabilities = parseProbabilities(item),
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
                map[id] = item
            }
            return map
        }

        private fun parseServices(array: JSONArray, dynamic: Map<String, JSONObject>): List<Service> =
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                val id = item.stringOrNull("id")
                val meta = id?.let { dynamic[it] }
                Service(
                    name = item.getString("name"),
                    status = item.getString("status"),
                    detail = item.getString("detail"),
                    id = meta?.stringOrNull("id"),
                    kind = meta?.stringOrNull("kind"),
                    target = meta?.stringOrNull("target"),
                    paused = meta?.optBoolean("paused", false) ?: false,
                )
            }

        private fun parseTranscript(array: JSONArray): List<Line> =
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                Line(
                    id = item.getString("id"),
                    speaker = item.getString("speaker"),
                    text = item.getString("text"),
                )
            }
    }
}
