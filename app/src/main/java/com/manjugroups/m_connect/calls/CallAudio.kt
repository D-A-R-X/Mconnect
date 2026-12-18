package com.manjugroups.m_connect.calls

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.util.Log

/** Audio helpers for the in-call screen and [CallManager]. */
object CallAudio {

    private val BLUETOOTH_TYPES: Set<Int> = buildSet {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
        }
    }

    private val HEADSET_TYPES: Set<Int> = buildSet {
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) add(AudioDeviceInfo.TYPE_USB_HEADSET)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
    }

    private val WIRED_HEADSET_TYPES: Set<Int> = buildSet {
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) add(AudioDeviceInfo.TYPE_USB_HEADSET)
    }

    /** A Bluetooth call device is connected (headset / car kit). */
    fun hasBluetooth(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.availableCommunicationDevices.any { it.type in BLUETOOTH_TYPES }
            } else {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in BLUETOOTH_TYPES }
            }
        }.getOrDefault(false)
    }

    /** A wired/USB headset is plugged in (ear is not on the phone earpiece). */
    fun wiredHeadsetConnected(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in WIRED_HEADSET_TYPES }
        }.getOrDefault(false)
    }

    /** Audio is going to a headset, so the ear is not on the phone. */
    fun headsetConnected(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADSET_TYPES }
        }.getOrDefault(false)
    }
}

/**
 * Screen off while the phone is at the ear (earpiece route), like the system
 * dialer. Process-wide so it follows the call, not one screen.
 */
class ProximityLock {
    private var lock: PowerManager.WakeLock? = null

    fun update(context: Context, snapshot: CallSnapshot) {
        val earPhase = snapshot.phase == CallPhase.DIALING ||
            snapshot.phase == CallPhase.ANSWERING ||
            snapshot.phase == CallPhase.ACTIVE
        val wanted = earPhase &&
            snapshot.route == CallAudioRoute.PHONE &&
            !snapshot.held &&
            !CallAudio.wiredHeadsetConnected(context)
        if (wanted) acquire(context) else release()
    }

    private fun acquire(context: Context) {
        if (lock?.isHeld == true) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
        lock = runCatching {
            pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "Mconnect:MmsCallProximity").apply {
                setReferenceCounted(false)
                acquire(MAX_HOLD_MS)
            }
        }.onFailure { Log.w("CallManager", "proximity lock unavailable", it) }.getOrNull()
    }

    fun release() {
        val held = lock ?: return
        lock = null
        runCatching { if (held.isHeld) held.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) }
    }

    private companion object {
        const val MAX_HOLD_MS = 4 * 60 * 60 * 1000L
    }
}
