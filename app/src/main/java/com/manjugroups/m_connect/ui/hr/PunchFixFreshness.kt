package com.manjugroups.m_connect.ui.hr

/** Uses the existing clock-in area's thirty-second freshness window. */
internal object PunchFixFreshness {
    fun isUsable(latitude: Double, longitude: Double, fixedAt: Long, now: Long,
                 maxAgeMillis: Long = 30_000): Boolean =
        now - fixedAt in 0..maxAgeMillis && latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
            !(latitude == 0.0 && longitude == 0.0)
}
