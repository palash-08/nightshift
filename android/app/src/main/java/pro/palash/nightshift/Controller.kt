package pro.palash.nightshift

import okhttp3.Credentials
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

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
    private val outstanding = ConcurrentHashMap.newKeySet<okhttp3.Call>()
    @Volatile private var closed = false

    fun state(): Room = parseRoom(get("/api/state"))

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

    fun transcribe(audio: ByteArray): String {
        val json = JSONObject(post("/api/transcribe", MP4, audio))
        return json.getString("text")
    }

    fun speech(id: String): ByteArray = getBytes("/api/speech/$id")

    fun close() {
        closed = true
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

    companion object {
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
            return Room(
                revision = json.getString("revision"),
                phase = json.getString("phase"),
                live = json.getBoolean("live"),
                services = parseServices(json.getJSONArray("services")),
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

        private fun parseServices(array: JSONArray): List<Service> =
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                Service(
                    name = item.getString("name"),
                    status = item.getString("status"),
                    detail = item.getString("detail"),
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
