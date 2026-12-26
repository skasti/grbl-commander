package no.grblcommander.machine.protocol

/** GRBL axis word. Report order, units and rotary configuration belong to the machine. */
enum class Axis {
    X, Y, Z, A, B, C, U, V, W;

    companion object {
        fun fromWord(word: String): Axis? = entries.firstOrNull { it.name == word }
    }
}
