package pro.palash.nightshift

import android.app.Activity
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// Main-thread only. Keep the authenticated client alive solely for the opted-in shift.
internal object Shift {
    var api by mutableStateOf<Controller?>(null)
    var connected by mutableStateOf(false)
    var activityClient: Controller? = null
    var action: AlertAction? = null
    var visible = false
        set(value) {
            field = value
            render?.invoke()
        }
    var render: (() -> Unit)? = null

    fun end() {
        val old = api
        api = null
        connected = false
        action = null
        if (old !== activityClient) old?.close()
    }
}

// Only immutable notification intents can reach this non-exported activity.
// The exported launcher never interprets action extras from other apps.
class AlertActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Shift.api != null) {
            Shift.action = AlertAction(intent.getStringExtra("revision").orEmpty(),
                intent.getStringExtra("kind").orEmpty())
        }
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

class AlertService : Service() {
    companion object { const val STOP = "pro.palash.nightshift.STOP_ALERTS" }
    private val notices by lazy { AlertNotifications(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val policy = AlertPolicy()
    private var latest: Room? = null
    private var cancel: (() -> Unit)? = null
    private var retry = 1000L
    private var generation = 0

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP || Shift.api == null || !notices.available()) {
            Shift.end()
            stopSelf()
        } else {
            startForeground(1001, notices.ongoing(false))
            Shift.render = ::render
            connect()
        }
        return START_NOT_STICKY
    }

    private fun connect() {
        val api = Shift.api ?: return
        val id = ++generation
        cancel?.invoke()
        cancel = api.watch({ room ->
            handler.post {
                if (id != generation || Shift.api !== api) return@post
                retry = 1000
                if (!Shift.connected) startForeground(1001, notices.ongoing(true))
                Shift.connected = true
                latest = room
                render()
            }
        }, {
            handler.post {
                if (id != generation || Shift.api !== api) return@post
                latest = null
                render()
                Shift.connected = false
                startForeground(1001, notices.ongoing(false))
                handler.postDelayed({ if (generation == id) connect() }, retry)
                retry = (retry * 2).coerceAtMost(30000)
            }
        })
    }

    private fun render() {
        when (policy.update(latest, Shift.visible)) {
            AlertChange.SHOW -> notices.incoming(checkNotNull(latest).revision)
            AlertChange.CLEAR -> notices.clear()
            AlertChange.NONE -> Unit
        }
    }

    override fun onDestroy() {
        generation++
        handler.removeCallbacksAndMessages(null)
        cancel?.invoke()
        Shift.render = null
        Shift.end()
        notices.clear()
        super.onDestroy()
    }
}
