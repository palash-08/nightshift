package pro.palash.nightshift

internal data class AlertAction(val revision: String, val kind: String) {
    fun matches(room: Room) = room.phase == "ringing" && revision == room.revision &&
        kind in setOf("answer", "hangup")
}

internal enum class AlertChange { SHOW, CLEAR, NONE }

internal class AlertPolicy {
    private var shown: String? = null

    fun update(room: Room?, visible: Boolean): AlertChange {
        val next = room?.takeIf { !visible && it.phase == "ringing" }?.revision
        if (next == shown) return AlertChange.NONE
        shown = next
        return if (next == null) AlertChange.CLEAR else AlertChange.SHOW
    }
}
