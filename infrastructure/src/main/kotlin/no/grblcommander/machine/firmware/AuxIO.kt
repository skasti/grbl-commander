package no.grblcommander.machine.firmware

/** The four auxiliary I/O counts reported by the firmware. */
data class AuxIO(
    val digitalInputs: Int,
    val digitalOutputs: Int,
    val analogInputs: Int,
    val analogOutputs: Int,
)