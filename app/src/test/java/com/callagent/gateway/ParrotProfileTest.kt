package com.callagent.gateway

import android.media.AudioDeviceInfo
import com.callagent.gateway.rtp.telephonyRoutesReady
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParrotProfileTest {
    @Test fun matchRequiresTheInspectedHandset() {
        assertTrue(DeviceProfile.matchesParrot("xt2533-4", "portov", "parrot", "sm7435"))
        assertTrue(DeviceProfile.matchesParrot("xt2533-4", "portov", "", "sm7435"))
        assertTrue(DeviceProfile.matchesParrot("xt2533-4", "portov", "parrot", ""))
        assertFalse(DeviceProfile.matchesParrot("xt2533-5", "portov", "parrot", "sm7435"))
        assertFalse(DeviceProfile.matchesParrot("xt2533-4", "other", "parrot", "sm7435"))
        assertFalse(DeviceProfile.matchesParrot("xt2533-4", "portov", "", ""))
        assertFalse(DeviceProfile.matchesParrot("xt2533-4", "portov", "kona", "sm8250"))
        assertFalse(DeviceProfile.matchesParrot("moto g100", "nio", "kona", "sm8250"))
    }

    @Test fun usesOnlyDigitalRoutesWithoutLegacyHalCommands() {
        val p = DeviceProfile.parrot()
        assertTrue(p.playbackToTelephonyTx && p.playbackStereo && !p.playbackLowLatency)
        assertTrue(p.voiceDownlinkWorks && p.captureFromTelephonyRx && p.requireTelephonyRoute)
        assertTrue(p.silenceLocalAudio && !p.requireSpeakerMode && !p.silenceFallback)
        assertTrue(p.incallMusicParam.isEmpty() && p.halCallActiveVsids.isEmpty())
        assertTrue(listOf(p.mixerSetupCmd, p.mixerRestoreCmd, p.mixerIncallMusicCmd,
            p.mixerVerifyCmd, p.mixerCaptureCmd).all { it.isEmpty() })
        assertTrue(p.rootPcm == null && p.rootCapture == null)
        assertFalse(p.a10Bridge)
        assertTrue(p.requiresRouteCheck)
        assertFalse(DeviceProfile.kalama().requiresRouteCheck)
        assertTrue(DeviceProfile.a10Cvh1().requiresRouteCheck)
        assertFalse(DeviceProfile.genericQualcomm().playbackToTelephonyTx)
    }

    @Test fun audioPassesOnlyWhileBothRoutesAreOnTheModem() {
        val tel = AudioDeviceInfo.TYPE_TELEPHONY
        assertFalse(telephonyRoutesReady(null, tel))
        assertFalse(telephonyRoutesReady(tel, null))
        assertTrue(telephonyRoutesReady(tel, tel))
        assertFalse(telephonyRoutesReady(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, tel))
        assertFalse(telephonyRoutesReady(tel, AudioDeviceInfo.TYPE_BUILTIN_MIC))
    }
}
