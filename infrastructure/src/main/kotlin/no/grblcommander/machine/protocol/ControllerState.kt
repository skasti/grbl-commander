package no.grblcommander.machine.protocol

import java.util.Locale

/** The state families defined by GRBL-compatible controller status reports. */
enum class ControllerStateType {
    IDLE,
    RUN,
    HOLD,
    TOOL,
    JOG,
    ALARM,
    DOOR,
    CHECK,
    HOME,
    SLEEP,
    UNKNOWN,
}

/** A controller state family and its optional numeric substate. */
@Suppress("unused")
data class ControllerState(val type: ControllerStateType, val code: Int? = null) {
    companion object {
        val IDLE = ControllerState(ControllerStateType.IDLE)
        val RUN = ControllerState(ControllerStateType.RUN)
        val HOLD = ControllerState(ControllerStateType.HOLD)
        val HOLD_0 = ControllerState(ControllerStateType.HOLD, 0)
        val HOLD_1 = ControllerState(ControllerStateType.HOLD, 1)
        val TOOL = ControllerState(ControllerStateType.TOOL)
        val JOG = ControllerState(ControllerStateType.JOG)
        val ALARM = ControllerState(ControllerStateType.ALARM)
        val DOOR = ControllerState(ControllerStateType.DOOR)
        val CHECK = ControllerState(ControllerStateType.CHECK)
        val HOME = ControllerState(ControllerStateType.HOME)
        val SLEEP = ControllerState(ControllerStateType.SLEEP)
        val UNKNOWN = ControllerState(ControllerStateType.UNKNOWN)

        /** Parses a state token without changing the raw value retained by [ControllerStatus]. */
        fun fromExecutionState(executionState: String): ControllerState {
            val type = when (executionState.substringBefore(':').uppercase(Locale.ROOT)) {
                "IDLE" -> ControllerStateType.IDLE
                "RUN" -> ControllerStateType.RUN
                "HOLD" -> ControllerStateType.HOLD
                "TOOL" -> ControllerStateType.TOOL
                "JOG" -> ControllerStateType.JOG
                "ALARM" -> ControllerStateType.ALARM
                "DOOR" -> ControllerStateType.DOOR
                "CHECK" -> ControllerStateType.CHECK
                "HOME" -> ControllerStateType.HOME
                "SLEEP" -> ControllerStateType.SLEEP
                else -> ControllerStateType.UNKNOWN
            }
            val code = executionState.substringAfter(':', "").toIntOrNull()
            return ControllerState(type, code)
        }
    }
}
