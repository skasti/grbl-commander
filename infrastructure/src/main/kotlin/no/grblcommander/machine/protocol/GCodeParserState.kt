package no.grblcommander.machine.protocol

data class GCodeParserState(
    val activeWorkCoordinateSystem: WorkCoordinateSystem? = null,
    val plane: Plane? = null,
    val units: Units? = null,
    val distanceMode: DistanceMode? = null,
    val feedMode: FeedMode? = null,
) {
    enum class Plane { XY, ZX, YZ }
    enum class Units { INCHES, MILLIMETERS }
    enum class DistanceMode { ABSOLUTE, INCREMENTAL }
    enum class FeedMode { INVERSE_TIME, UNITS_PER_MINUTE, UNITS_PER_REVOLUTION }

    internal fun merge(report: GCodeParserState): GCodeParserState = GCodeParserState(
        activeWorkCoordinateSystem = report.activeWorkCoordinateSystem ?: activeWorkCoordinateSystem,
        plane = report.plane ?: plane,
        units = report.units ?: units,
        distanceMode = report.distanceMode ?: distanceMode,
        feedMode = report.feedMode ?: feedMode,
    )

    companion object {
        private val empty = GCodeParserState()

        /** Returns only the groups observed in this report, or null if none were recognized. */
        internal fun parse(line: String): GCodeParserState? {
            if (!line.startsWith("[GC:") || !line.endsWith(']')) return null
            val words = line.substring(4, line.lastIndex)
            if ('[' in words || ']' in words) return null
            var result = empty
            for (word in words.split(' ')) {
                result = when (word) {
                    "G17" -> result.copy(plane = Plane.XY)
                    "G18" -> result.copy(plane = Plane.ZX)
                    "G19" -> result.copy(plane = Plane.YZ)
                    "G20" -> result.copy(units = Units.INCHES)
                    "G21" -> result.copy(units = Units.MILLIMETERS)
                    "G90" -> result.copy(distanceMode = DistanceMode.ABSOLUTE)
                    "G91" -> result.copy(distanceMode = DistanceMode.INCREMENTAL)
                    "G93" -> result.copy(feedMode = FeedMode.INVERSE_TIME)
                    "G94" -> result.copy(feedMode = FeedMode.UNITS_PER_MINUTE)
                    "G95" -> result.copy(feedMode = FeedMode.UNITS_PER_REVOLUTION)
                    else -> {
                        val wcs = WorkCoordinateSystem.entries.firstOrNull { it.code == word } ?: continue
                        result.copy(activeWorkCoordinateSystem = wcs)
                    }
                }
            }
            return result.takeUnless { it == empty }
        }
    }
}
