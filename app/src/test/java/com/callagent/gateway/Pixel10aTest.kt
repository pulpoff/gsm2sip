package com.callagent.gateway

import org.junit.Assert.*
import org.junit.Test

class Pixel10aTest {
    @Test fun onlyTestedStockBuildMatches() {
        val build = "CP3A.260905.009"
        assertTrue(DeviceProfile.matchesStallion("stallion", "pixel 10a", "tensor g4", build))
        assertFalse(DeviceProfile.matchesStallion("other", "pixel 10a", "tensor g4", build))
        assertFalse(DeviceProfile.matchesStallion("stallion", "pixel 9a", "tensor g4", build))
        assertFalse(DeviceProfile.matchesStallion("stallion", "pixel 10a", "tensor g2", build))
        assertFalse(DeviceProfile.matchesStallion("stallion", "pixel 10a", "tensor g4", build + ".A1"))
    }

    @Test fun digitalAudioInBothDirections() {
        val p = DeviceProfile.stallion()
        assertTrue(p.playbackStereo && p.incallMusicBeforeTrack && p.playbackToTelephonyTx)
        assertFalse(p.requireSpeakerMode || p.silenceFallback)
        val capture = requireNotNull(p.rootCapture)
        assertEquals(0, capture.card)
        assertEquals(20, capture.device)
        assertEquals(48000, capture.rate)
        assertTrue(capture.setupCmd.contains("'Incall Capture Stream0' DL"))
        assertTrue(capture.restoreCmd.contains("'Incall Capture Stream0' Off"))
        for (mute in listOf("Incall Mic Mute", "Incall Sink Mute")) {
            assertTrue(p.mixerSetupCmd.contains("'$mute' 1"))
            assertTrue(p.mixerRestoreCmd.contains("'$mute' 0"))
        }
    }

    @Test fun gainChangesStayOnThePixel10a() {
        val p = DeviceProfile.stallion()
        assertEquals(2, p.captureGain)
        assertTrue(p.softLimitCapture)
        assertEquals(1, p.playbackGain)
        assertEquals(3.0, p.playbackGainDb, 0.0001)

        val pixel7 = DeviceProfile.tensorGs201()
        assertEquals(4, pixel7.captureGain)
        assertFalse(pixel7.softLimitCapture)
        assertEquals(0.0, pixel7.playbackGainDb, 0.0001)
    }
}
