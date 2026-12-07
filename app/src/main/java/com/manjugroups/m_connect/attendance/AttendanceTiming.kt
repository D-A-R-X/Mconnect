package com.manjugroups.m_connect.attendance

/** Monotonic durations and fixed labels only; never retains punch data. */
internal class AttendanceTiming(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    enum class Flow(val wireValue: String) { LOCATION("location"), SELFIE("selfie"), PUNCH_IN("punch_in"), PUNCH_OUT("punch_out") }
    enum class Stage(val wireValue: String) {
        GPS("gps"), PHOTO_PREPARATION("photo_preparation"), PHOTO_UPLOAD("photo_upload"),
        UPLOAD_WAIT("upload_wait"), PUNCH_API("punch_api"), CONFIRMATION("confirmation"), TRACKING_REFRESH("tracking_refresh")
    }
    enum class Outcome(val wireValue: String) { SUCCESS("success"), FAILED("failed"), OFFLINE("offline"), CANCELLED("cancelled") }
    private val started = now()
    private val stages = linkedMapOf<Stage, Long>()
    private var finished = false
    suspend fun <T> stage(stage: Stage, work: suspend () -> T): T {
        val start = now()
        try { return work() } finally { stages[stage] = (stages[stage] ?: 0) + (now() - start).coerceAtLeast(0) }
    }
    fun finish(flow: Flow, outcome: Outcome, emit: (Flow, Outcome, Long, Map<Stage, Long>) -> Unit) {
        if (finished) return
        finished = true
        // Reporting is best effort and must not change success, failure or cancellation.
        runCatching { emit(flow, outcome, (now() - started).coerceAtLeast(0), stages.toMap()) }
    }
}
