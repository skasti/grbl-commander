package no.grblcommander.machine.protocol

enum class WorkCoordinateSystem(val code: String) {
    G54("G54"), G55("G55"), G56("G56"), G57("G57"), G58("G58"), G59("G59"),
    G59_1("G59.1"), G59_2("G59.2"), G59_3("G59.3");

    companion object {
        internal fun fromCode(code: String): WorkCoordinateSystem? = entries.firstOrNull { it.code == code }
    }
}

/** The session resolves coordinates across reports. [fields] always contains only the current report. */
data class ControllerStatus(
    val executionState: String,
    val machinePosition: Coordinates = Coordinates(),
    val workPosition: Coordinates = Coordinates(),
    val workCoordinateOffset: Coordinates = Coordinates(),
    /** Includes optional/unknown grblHAL fields without assuming capability support. */
    val fields: Map<String, String>,
    val diameterMode: Boolean? = when (fields["D"]) {
        "1" -> true
        "0" -> false
        else -> null
    },
) {
    // Source compatibility for callers constructing status fixtures during migration.
    constructor(
        executionState: String, machinePosition: List<Double>?, workPosition: List<Double>?,
        workCoordinateOffset: List<Double>?, fields: Map<String, String>,
    ) : this(
        executionState, Coordinates(machinePosition.orEmpty()), Coordinates(workPosition.orEmpty()),
        Coordinates(workCoordinateOffset.orEmpty()), fields,
    )

    /** Case-insensitive state type and numeric substate; [executionState] retains the exact token. */
    val state: ControllerState = ControllerState.fromExecutionState(executionState)

    /** Executing N word sampled in this report, when supplied by the controller. */
    val executingLineNumber: Int? = fields["Ln"]?.takeIf { value ->
        value.isNotEmpty() && value.all { it in '0'..'9' }
    }?.toIntOrNull()?.takeIf { it <= GrblProtocol.MAX_LINE_NUMBER }

    /** Core includes $C:1 only while blocking; FW marks its all-fields report. */
    val blockingCriticalEvent: Boolean? = when {
        fields[$$"$C"] == "1" -> true
        fields[$$"$C"] == null && fields["FW"] == "grblHAL" -> false
        else -> null
    }

    val isAlarm: Boolean = state.type == ControllerStateType.ALARM
    /** Alarm substatus is optional; never interpret Hold/Run substates as alarm codes. */
    val alarmCode: Int? = state.code?.takeIf { isAlarm && it > 0 }
}
