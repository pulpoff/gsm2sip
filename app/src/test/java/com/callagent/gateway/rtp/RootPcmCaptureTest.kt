package com.callagent.gateway.rtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootPcmCaptureTest {

    @Test
    fun commandKeepsStdoutForAudioAndReportsThePidOnStderr() {
        val cmd = RootPcmCapture.command("tinymix 'Incall Capture Stream0' DL 2>/dev/null", 0, 20, 48000)
        assertEquals(
            "{ tinymix 'Incall Capture Stream0' DL 2>/dev/null; } >/dev/null 2>&1; " +
                "echo gsm2sip-pid:\$\$ >&2; " +
                "exec /data/local/tmp/tinycap -- -D 0 -d 20 -c 1 -r 48000 -b 16",
            cmd
        )
        // exec, so the pid that was printed is tinycap's own
        assertTrue(cmd.contains("; exec "))
        // tinycap's stderr is no longer thrown away
        assertFalse(cmd.endsWith("2>/dev/null"))
    }

    @Test
    fun commandWithoutSetupIsJustThePidAndTinycap() {
        assertEquals(
            "echo gsm2sip-pid:\$\$ >&2; exec /data/local/tmp/tinycap -- -D 1 -d 2 -c 1 -r 16000 -b 16",
            RootPcmCapture.command("", 1, 2, 16000)
        )
    }
}
