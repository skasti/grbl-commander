package no.grblcommander.machine.session

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MachineSnapshotTest {
    @Test fun `status freshness includes both ends of the three second window`() {
        val now = Instant.EPOCH
        val oldestFreshReport = now.minusSeconds(3)

        assertTrue(MachineSnapshot(reportedAt = now).isFresh { now })
        assertTrue(MachineSnapshot(reportedAt = oldestFreshReport).isFresh { now })
        assertFalse(MachineSnapshot(reportedAt = oldestFreshReport.minusNanos(1)).isFresh { now })
        assertFalse(MachineSnapshot(reportedAt = now.plusNanos(1)).isFresh { now })
        assertFalse(MachineSnapshot().isFresh { now })
    }
}
