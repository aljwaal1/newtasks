package com.aljwaal.newtasks

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlarmAlertPolicyTest {
    @Test fun mutedAlarmKeepsVibrationWithoutTryingSound() {
        val calls = mutableListOf<String>()
        val result = AlarmAlertPolicy.dispatch(
            mode = AlarmSoundMode.NORMAL_ALARM,
            readStream = { stream ->
                assertEquals(AudioManager.STREAM_ALARM, stream)
                AlarmStreamVolume(volume = 0, muted = false)
            },
            vibrate = { calls.add("vibration") },
            play = { calls.add("sound") }
        )
        assertEquals(listOf("vibration"), calls)
        assertEquals(AlarmAudioStatus.SYSTEM_MUTED, result.audioStatus)
        assertNull(result.audioFailure)
    }

    @Test fun loudMusicAndNotificationStreamsDoNotOverrideZeroOrMutedAlarmVolume() {
        listOf(AlarmStreamVolume(0, false), AlarmStreamVolume(6, true)).forEach { alarm ->
            val reads = mutableListOf<Int>()
            val streams = mapOf(
                AudioManager.STREAM_ALARM to alarm,
                AudioManager.STREAM_MUSIC to AlarmStreamVolume(14, false),
                AudioManager.STREAM_NOTIFICATION to AlarmStreamVolume(7, false)
            )
            val result = AlarmAlertPolicy.dispatch(
                mode = AlarmSoundMode.GENTLE_ONCE,
                readStream = { stream -> reads.add(stream); streams.getValue(stream) },
                vibrate = {},
                play = { error("Other system streams must never override a muted alarm") }
            )
            assertEquals(listOf(AudioManager.STREAM_ALARM), reads)
            assertEquals(AlarmAudioStatus.SYSTEM_MUTED, result.audioStatus)
        }
    }

    @Test fun vibrateOnlyDoesNotEvenReadAudioSettings() {
        val calls = mutableListOf<String>()
        val result = AlarmAlertPolicy.dispatch(
            mode = AlarmSoundMode.VIBRATE_ONLY,
            readStream = { error("blocked mode must not touch the audio manager") },
            vibrate = { calls.add("vibration") },
            play = { error("blocked mode must not play") }
        )
        assertEquals(listOf("vibration"), calls)
        assertEquals(AlarmAudioStatus.MODE_VIBRATE_ONLY, result.audioStatus)
    }

    @Test fun audioFailureDoesNotFailOrRepeatVibration() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("synthetic track init error")
        val result = AlarmAlertPolicy.dispatch(
            mode = AlarmSoundMode.GENTLE_ONCE,
            readStream = { AlarmStreamVolume(volume = 3, muted = false) },
            vibrate = { calls.add("vibration") },
            play = { calls.add("sound"); throw failure }
        )
        assertEquals(listOf("vibration", "sound"), calls)
        assertEquals(AlarmAudioStatus.FAILED, result.audioStatus)
        assertEquals(failure, result.audioFailure)
        assertNull(result.vibrationFailure)
    }

    @Test fun vibrationFailureDoesNotPreventAlarmSound() {
        val calls = mutableListOf<String>()
        val failure = IllegalStateException("synthetic vibration service failure")
        val result = AlarmAlertPolicy.dispatch(
            mode = AlarmSoundMode.NORMAL_ALARM,
            readStream = { AlarmStreamVolume(volume = 3, muted = false) },
            vibrate = { throw failure },
            play = { calls.add("sound") }
        )
        assertEquals(listOf("sound"), calls)
        assertEquals(AlarmAudioStatus.STARTED, result.audioStatus)
        assertEquals(failure, result.vibrationFailure)
    }

    @Test fun systemAudioQueryFailureLeavesVibrationEligible() {
        var vibrationCount = 0
        val failure = SecurityException("synthetic volume query failure")
        val result = AlarmAlertPolicy.dispatch(
            mode = AlarmSoundMode.GENTLE_ONCE,
            readStream = { throw failure },
            vibrate = { vibrationCount++ },
            play = { error("unsafe to play without volume state") }
        )
        assertEquals(1, vibrationCount)
        assertEquals(AlarmAudioStatus.FAILED, result.audioStatus)
        assertEquals(failure, result.audioFailure)
    }
}
