package pro.palash.nightshift

internal data class AlertAction(val incidentId: String, val kind: String, val reminderId: String? = null) {
    fun matches(room: Room) = room.phase == "ringing" && incidentId.isNotBlank() &&
        incidentId == room.incidentId && reminderId == room.reminder?.id && kind in setOf("answer", "hangup")
}

internal data class AlertKey(val incidentId: String?, val reminderId: String?)
internal val Room.alertKey get() = AlertKey(incidentId, reminder?.id)
internal enum class AlertChange { SHOW, REFRESH, CLEAR, NONE }

internal class AlertPolicy {
    private data class Alert(val key: AlertKey, val title: String, val detail: String?)
    private var shown: Alert? = null
    private var lastAlerted: AlertKey? = null

    // The notification and the foreground ringtone share one audible alert per call.
    fun claimSound(key: AlertKey): Boolean {
        if (lastAlerted == key) return false
        lastAlerted = key
        return true
    }

    fun update(room: Room?, visible: Boolean): AlertChange {
        val next = room?.takeIf { !visible && it.phase == "ringing" }?.let {
            Alert(it.alertKey, it.alertTitle, it.reminder?.message ?: it.failingService?.detail)
        }
        val previous = shown
        shown = next
        return when {
            next == previous -> AlertChange.NONE
            next == null -> AlertChange.CLEAR
            claimSound(next.key) -> AlertChange.SHOW
            else -> AlertChange.REFRESH
        }
    }
}
