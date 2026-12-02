package no.grblcommander.machine.protocol

/** One report, without predicted coordinates or inferred completion. */
data class ControllerStatus(
    val executionState: String,
    val machinePosition: List<Double>?,
    val workPosition: List<Double>?,
    val workCoordinateOffset: List<Double>?,
    /** Includes optional/unknown grblHAL fields without assuming capability support. */
    val fields: Map<String, String>,
) {
    /** Case-insensitive state type and numeric substate; [executionState] retains the exact token. */
    val state: ControllerState get() = ControllerState.fromExecutionState(executionState)

    /** Executing N word sampled in this report, when supplied by the controller. */
    val executingLineNumber: Int? get() = fields["Ln"]?.takeIf { value ->
        value.isNotEmpty() && value.all { it in '0'..'9' }
    }?.toIntOrNull()?.takeIf { it <= GrblProtocol.MAX_LINE_NUMBER }

    /** Core includes $C:1 only while blocking; FW marks its all-fields report. */
    val blockingCriticalEvent: Boolean? get() = when {
        fields[$$"$C"] == "1" -> true
        fields[$$"$C"] == null && fields["FW"] == "grblHAL" -> false
        else -> null
    }

    val isAlarm: Boolean get() = state.type == ControllerStateType.ALARM
    /** Alarm substatus is optional; never interpret Hold/Run substates as alarm codes. */
    val alarmCode: Int? get() = state.code?.takeIf { isAlarm && it > 0 }
}
