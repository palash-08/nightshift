package pro.palash.nightshift

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// All changes run on the main thread. Only an opted-in shift can outlive the ViewModel.
internal object Shift {
    var api by mutableStateOf<Controller?>(null)
    var connected by mutableStateOf(false)
    var session: SessionHolder? = null
    var latest: Room? = null
    var action by mutableStateOf<AlertAction?>(null)
    var acknowledged: AlertKey? = null
    var resumed = false
    var render: (() -> Unit)? = null
    var stop: (() -> Unit)? = null
    var message: String? = null
    val policy = AlertPolicy()

    fun publish(client: Controller, room: Room): Boolean {
        if (client.isExpired) return false
        val holder = session?.takeIf { it.client === client }
        if (room.olderThan(holder?.room) || (api === client && room.olderThan(latest))) return false
        holder?.apply {
            this.room = room
            offline = false
        }
        if (api === client) {
            latest = room
            render?.invoke()
        }
        return true
    }

    fun unauthorized(client: Controller) {
        Handler(Looper.getMainLooper()).post {
            val holder = session
            if (api !== client && holder?.client !== client) return@post
            if (api !== client && holder?.client === client && holder.connecting) return@post
            val expired = "Session expired or password changed. Please reconnect."
            if (api === client) {
                end()
                stop?.invoke()
            }
            if (holder?.client === client) holder.disconnect(expired) else message = expired
        }
    }

    fun end() {
        val old = api
        api = null
        connected = false
        latest = null
        action = null
        policy.update(null, false)
        if (old !== session?.client) old?.close()
    }
}

// Only immutable notification intents can reach this non-exported activity.
// The exported launcher never interprets action extras from other apps.
class AlertActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Shift.api != null) {
            Shift.action = AlertAction(intent.getStringExtra("incident").orEmpty(),
                intent.getStringExtra("kind").orEmpty(), intent.getStringExtra("reminder"))
        }
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

class AlertService : Service() {
    companion object { const val STOP = "pro.palash.nightshift.STOP_ALERTS" }
    private val notices by lazy { AlertNotifications(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var cancel: (() -> Unit)? = null
    private var retry = 1000L
    private var generation = 0
    private var lastStartId = 0
    private var waitingForFrame = false
    private val renderCallback: () -> Unit = ::render
    private val stopCallback: () -> Unit = { stopSelf(lastStartId) }
    private val fallback = Runnable {
        waitingForFrame = false
        renderNow()
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == STOP || Shift.api == null || !notices.available()) {
            Shift.end()
            stopSelf(startId)
        } else if (foreground(false, startId)) {
            Shift.stop = stopCallback
            Shift.render = renderCallback
            render()
            connect()
        }
        return START_NOT_STICKY
    }

    private fun foreground(connected: Boolean, startId: Int? = null): Boolean = try {
        startForeground(1001, notices.ongoing(connected))
        Shift.connected = connected
        true
    } catch (e: RuntimeException) {
        Log.w("AlertService", "Unable to start foreground alerts", e)
        Shift.session?.error = "Android could not start background alerts."
        Shift.end()
        if (startId != null) stopSelf(startId) else stopSelf(lastStartId)
        false
    }

    private fun connect() {
        val api = Shift.api ?: return
        val id = ++generation
        cancel?.invoke()
        cancel = api.watch({ room ->
            handler.post {
                if (id != generation || Shift.api !== api || api.isExpired) return@post
                retry = 1000
                if (!Shift.connected && !foreground(true)) return@post
                Shift.publish(api, room)
            }
        }, {
            handler.post {
                if (id != generation || Shift.api !== api || api.isExpired) return@post
                if (!foreground(false)) return@post
                // Preserve the last known alert until the controller actually clears it.
                handler.postDelayed({
                    if (generation == id && Shift.api === api && !api.isExpired) connect()
                }, retry)
                retry = (retry * 2).coerceAtMost(30000)
            }
        }, {
            Thread({
                if (generation == id && Shift.api === api && !api.isExpired) {
                    runCatching {
                        val state = api.state()
                        handler.post {
                            if (generation == id && Shift.api === api && !api.isExpired) Shift.publish(api, state)
                        }
                    }
                }
            }, "nightshift-auth-probe").apply {
                isDaemon = true
                start()
            }
        })
    }

    private fun render() {
        val room = Shift.latest
        if (Shift.resumed && room?.phase == "ringing" && Shift.acknowledged != room.alertKey) {
            // Give Compose one short chance to display the alert. Heartbeats must
            // never postpone the fallback if rendering stalls.
            if (!waitingForFrame) {
                waitingForFrame = true
                handler.postDelayed(fallback, 250)
            }
            return
        }
        handler.removeCallbacks(fallback)
        waitingForFrame = false
        renderNow()
    }

    private fun renderNow() {
        val room = Shift.latest
        val visible = Shift.resumed && room != null && Shift.acknowledged == room.alertKey
        when (Shift.policy.update(room, visible)) {
            AlertChange.SHOW -> notices.incoming(checkNotNull(room))
            AlertChange.REFRESH -> notices.incoming(checkNotNull(room), refresh = true)
            AlertChange.CLEAR -> notices.clear()
            AlertChange.NONE -> Unit
        }
    }

    override fun onDestroy() {
        generation++
        handler.removeCallbacksAndMessages(null)
        cancel?.invoke()
        val isCurrent = Shift.stop === stopCallback
        if (Shift.render === renderCallback) Shift.render = null
        if (isCurrent) {
            Shift.stop = null
            Shift.end()
        }
        if (isCurrent || Shift.api == null) notices.clear()
        super.onDestroy()
    }
}
