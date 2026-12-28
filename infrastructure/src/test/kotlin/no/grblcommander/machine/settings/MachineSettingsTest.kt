package no.grblcommander.machine.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class MachineSettingsTest {
    @Test fun lookupObservesOnlyChangesToTheRequestedId() = runBlocking {
        val settings = MutableMachineSettings()
        val rate = settings[110]
        assertSame(rate, settings[110])
        assertTrue(settings.snapshot().isEmpty())
        val values = mutableListOf<MachineSetting>()
        val collector = launch(Dispatchers.Unconfined) { rate.collect { values.add(it) } }
        try {
            settings.accept("$120=100")
            assertEquals(MachineSetting(120, "100"), settings[120].value)
            settings.accept("$110=5000")
            settings.accept("$110=5000")
            settings.accept("$110")
            settings.accept("$110=6000")
            settings.clear()
            assertSame(rate, settings[110])
            assertEquals(
                listOf(MachineSetting(110), MachineSetting(110, "5000"), MachineSetting(110, "6000"), MachineSetting(110)),
                values,
            )
        } finally {
            collector.cancel()
        }
    }

    @Test fun preservesReportedTextAndDistinguishesMissingZeroAndEmpty() {
        val settings = MutableMachineSettings()
        settings.accept("$0=10")
        settings.accept("$20=0")
        settings.accept("$110=5000.000")
        settings.accept("$300= My CNC=a=b ")
        settings.accept("$301=")
        settings.accept("$98765=N/A")

        val snapshot = settings.snapshot()
        assertEquals(6, snapshot.size)
        assertTrue(0 in snapshot)
        assertEquals(MachineSetting(0, "10"), snapshot[0])
        assertEquals("0", snapshot[20]?.value)
        assertEquals("5000.000", snapshot[110]?.value)
        assertEquals(" My CNC=a=b ", snapshot[300]?.value)
        assertEquals("", snapshot[301]?.value)
        assertEquals("N/A", snapshot[98765]?.value)
        assertFalse(302 in snapshot)
        assertNull(snapshot[302])
    }

    @Test fun ignoresMalformedIdsAndUnrelatedReports() {
        val settings = MutableMachineSettings()
        settings.accept("$110=5000")
        listOf(
            "", "ok", "110=1", "$110", "$=1", "$-1=1", "$+110=1", "$110 =1", "$ 110=1",
            "$1.1=1", "$2147483648=1", "$$=110", "[SETTING:110|0|X-axis maximum rate]", "<Idle|MPos:0,0,0>",
        ).forEach(settings::accept)

        assertEquals(mapOf(110 to MachineSetting(110, "5000")), settings.snapshot())
    }

    @Test fun updatesOnlyTheReportedIdAndKeepsEarlierSnapshotsStable() {
        val settings = MutableMachineSettings()
        val empty = settings.snapshot()
        settings.accept("$110=5000")
        settings.accept("$120=100")
        val first = settings.snapshot()
        settings.accept("$110=6000")
        val second = settings.snapshot()
        settings.clear()

        assertEquals(0, empty.size)
        assertEquals("5000", first[110]?.value)
        assertEquals("6000", second[110]?.value)
        assertEquals("100", second[120]?.value)
        assertEquals(setOf(110, 120), second.keys)
        assertEquals(2, second.size)
        assertEquals(0, settings.snapshot().size)
    }
}
