package no.grblcommander.machine.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SettingMetadataTest {
    private val report = "[SETTING:110|10|X-axis maximum rate|mm/min|6|#####0.000|0.0|20000|1|0]"

    @Test fun metadataAndValuesMergeInEitherOrderOnTheSameFlow() {
        val expected = MachineSetting(
            id = 110,
            value = "5000.000",
            name = "X-axis maximum rate",
            metadata = SettingMetadata(
                10, "mm/min", 6, "#####0.000", "0.0", "20000", rebootRequired = true, allowNull = false,
            ),
        )
        val settings = MutableMachineSettings()
        val rate = settings[110]
        settings.accept(report)
        assertEquals(expected.copy(value = null), rate.value)
        assertEquals(SettingDataType.DECIMAL, rate.value.metadata?.dataType)
        settings.accept("$110=5000.000")
        assertEquals(expected, rate.value)

        settings.clear()
        settings.accept("$110=5000.000")
        assertNull(rate.value.metadata)
        settings.accept(report)
        assertEquals(expected, rate.value)
        val saved = settings.snapshot()
        settings.accept("[SETTING:110|11|New name||5||||0|1|extension]")
        val updated = SettingMetadata(11, null, 5, null, null, null, rebootRequired = false, allowNull = true)
        assertEquals(expected.copy(name = "New name", metadata = updated), rate.value)
        assertEquals(expected, saved[110])
    }

    @Test fun optionalFieldsAndUnknownTypesRemainDistinctFromFalseAndZero() {
        val settings = MutableMachineSettings()
        settings.accept("[SETTING:1|0|Mode||3|Off,On,Auto||]")
        val mode = assertNotNull(settings[1].value.metadata)
        assertEquals(SettingMetadata(0, null, 3, "Off,On,Auto", null, null, null, null), mode)
        assertEquals(SettingDataType.RADIO_BUTTONS, mode.dataType)
        settings.accept("[SETTING:2||Plugin||42||||0]")
        val plugin = assertNotNull(settings[2].value.metadata)
        assertEquals(SettingMetadata(null, null, 42, null, null, null, rebootRequired = false, allowNull = null), plugin)
        assertNull(plugin.dataType)
        settings.accept("[SETTING:3|1|Label|||||||]")
        assertEquals(SettingMetadata(1, null, null, null, null, null, null, null), settings[3].value.metadata)
    }

    @Test fun malformedRecordsCannotReplaceAnObservation() {
        val settings = MutableMachineSettings()
        settings.accept(report)
        val before = settings.snapshot()
        listOf(
            report.dropLast(1), "[SETTING:110|1|Truncated]", report.replace("110", "-1"),
            report.replace("110", "2147483648"), report.replace("|10|", "|x|"),
            report.replace("|6|", "|+5|"), report.replace("|1|0]", "|2|0]"),
            report.replace("|1|0]", "|0|true]"), report.replace("SETTING:", "SETTINGDESCR:"),
        ).forEach(settings::accept)
        assertEquals(before, settings.snapshot())
    }
}
