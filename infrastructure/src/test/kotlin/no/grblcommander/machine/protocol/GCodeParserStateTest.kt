package no.grblcommander.machine.protocol

import no.grblcommander.machine.protocol.GCodeParserState.DistanceMode
import no.grblcommander.machine.protocol.GCodeParserState.FeedMode
import no.grblcommander.machine.protocol.GCodeParserState.Plane
import no.grblcommander.machine.protocol.GCodeParserState.Units
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GCodeParserStateTest {
    @Test fun `upstream and FlexiHAL modal groups tolerate optional words`() {
        assertEquals(
            GCodeParserState(WorkCoordinateSystem.G59_3, Plane.XY, Units.MILLIMETERS, DistanceMode.ABSOLUTE, FeedMode.UNITS_PER_MINUTE),
            GCodeParserState.parse("[GC:G0 G59.3 G92 G17 G21 G66 G90 G94 G40 G49 G98 G50 M5 M9 T0 F0 S0]"),
        )
        assertEquals(
            GCodeParserState(WorkCoordinateSystem.G55, Plane.ZX, Units.INCHES, DistanceMode.INCREMENTAL, FeedMode.UNITS_PER_REVOLUTION),
            GCodeParserState.parse("[GC:G1 G55 G7 G18 G20 G91 G95 G97 G49 G98 G50 M5 M9 T1 F2 S0]"),
        )
    }

    @Test fun `malformed or unrelated lines and unsupported words supply no observations`() {
        for (line in listOf("[GC:G59.4 G170 G2 G90.1 G94x]", "[GC:G54", "[MSG:G54]", "[GC:G54][GC:G55]")) {
            assertNull(GCodeParserState.parse(line))
        }
    }

    @Test fun `partial reports contain only observed groups`() {
        assertEquals(GCodeParserState(plane = Plane.YZ, feedMode = FeedMode.INVERSE_TIME), GCodeParserState.parse("[GC:G19 G93]"))
    }

    @Test fun `merge replaces observed groups and retains the rest`() {
        val previous = GCodeParserState(
            WorkCoordinateSystem.G54, Plane.XY, Units.MILLIMETERS, DistanceMode.ABSOLUTE, FeedMode.UNITS_PER_MINUTE,
        )
        val report = GCodeParserState(plane = Plane.YZ, feedMode = FeedMode.INVERSE_TIME)
        assertEquals(previous.copy(plane = Plane.YZ, feedMode = FeedMode.INVERSE_TIME), previous.merge(report))
        assertEquals(report, GCodeParserState().merge(report))
    }
}
