package com.manjugroups.m_connect.attendance

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AttendanceTimingTest {
    @Test fun durationsIncludeFailedStagesAndFinishOnlyOnce() = runBlocking {
        var now = 0L
        val timing = AttendanceTiming { now }
        val error = IllegalStateException("private data")
        val caught = runCatching { timing.stage(AttendanceTiming.Stage.PUNCH_API) { now = 90; throw error } }.exceptionOrNull()
        assertSame(error, caught)
        now = 100
        var emitted = 0
        var capturedTotal: Long? = null
        var capturedStages: Map<AttendanceTiming.Stage, Long>? = null
        val emit: (AttendanceTiming.Flow, AttendanceTiming.Outcome, Long, Map<AttendanceTiming.Stage, Long>) -> Unit = { _, _, total, stages ->
            emitted++
            capturedTotal = total
            capturedStages = stages
        }
        timing.finish(AttendanceTiming.Flow.PUNCH_IN, AttendanceTiming.Outcome.FAILED, emit)
        timing.finish(AttendanceTiming.Flow.PUNCH_IN, AttendanceTiming.Outcome.FAILED, emit)
        assertEquals(1, emitted)
        assertEquals(100L, capturedTotal)
        assertEquals(mapOf(AttendanceTiming.Stage.PUNCH_API to 90L), capturedStages)
    }

    @Test fun telemetryFailureCannotBreakAttendance() {
        AttendanceTiming { 0 }.finish(AttendanceTiming.Flow.PUNCH_OUT, AttendanceTiming.Outcome.SUCCESS) { _, _, _, _ -> error("reporter unavailable") }
    }
}
