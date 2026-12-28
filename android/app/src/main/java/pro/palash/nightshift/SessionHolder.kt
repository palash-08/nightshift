package pro.palash.nightshift

import android.app.Application
import android.content.Context
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*

internal class SessionHolder(app: Application) : AndroidViewModel(app) {
    var client by mutableStateOf(Shift.api)
    var room by mutableStateOf(Shift.latest)
    var error by mutableStateOf(Shift.message)
    var offline by mutableStateOf(false)
    var connecting by mutableStateOf(false)
    private val preferences = app.getSharedPreferences("MainActivity", Context.MODE_PRIVATE)
    var muted by mutableStateOf(preferences.getBoolean("muteReplies", false))
        private set

    fun toggleMute() {
        muted = !muted
        preferences.edit().putBoolean("muteReplies", muted).apply()
    }

    val origin get() = preferences.getString("origin", "").orEmpty()

    init {
        Shift.message = null
        Shift.session = this
    }

    fun connect(url: String, password: String) {
        if (client != null || connecting) return
        val api = try {
            Controller(url.trim(), password, Shift::unauthorized)
        } catch (_: IllegalArgumentException) {
            error = "Enter the controller HTTPS origin without a path."
            return
        }
        client = api
        connecting = true
        error = null
        viewModelScope.launch {
            try {
                val state = withContext(Dispatchers.IO) { api.state() }
                if (client !== api || api.isExpired) return@launch
                preferences.edit().putString("origin", url.trim()).apply()
                Shift.publish(api, state)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (client === api) {
                    val message = when (e.message) {
                        "HTTP 401" -> "Incorrect operator password."
                        "HTTP 429" -> "Too many attempts. Wait 30s and retry."
                        else -> "Could not connect (${e.javaClass.simpleName}). Check the address and private network."
                    }
                    disconnect(message)
                }
            } finally {
                if (client === api) connecting = false
            }
        }
    }

    fun disconnect(message: String? = null) {
        val old = client
        client = null
        room = null
        connecting = false
        offline = false
        error = message
        if (Shift.api !== old) old?.close()
    }

    override fun onCleared() {
        if (Shift.session === this) Shift.session = null
        if (Shift.api !== client) client?.close()
        super.onCleared()
    }
}
