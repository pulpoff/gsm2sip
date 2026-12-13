package com.callagent.gateway
import org.junit.Test
class A10RouteTest {
@Test fun lifecycle() {
    val k=A10Bridge.KEY
    val off="$k=false"; val on="$k=true"
    var cases=0
    fun expect(value: Boolean, why: String) { check(value){why}; println("PASS $why"); cases++ }
    val id="RP1A.200720.012.A105FNXXS8CVH1"
    expect(A10Bridge.matches("sm-a105fn","a10","exynos7884B",id),"correct build")
    expect(!A10Bridge.matches("SM-A105FN","a10","exynos7884B",id+"x"),"other firmware excluded")
    expect(!A10Bridge.matches("SM-G970F","beyond0","exynos9820",id),"S10e excluded")
    expect(!A10Bridge.matches("SM-A105FN","a10","exynos9820",id),"wrong audio hardware excluded")
    var active=false
    var state=off
    val writes=mutableListOf<String>()
    val normal=A10Bridge({active},{state},{ writes.add(it); state=it })
    expect(!normal.open() && writes.isEmpty(),"idle call guard")
    active=true; state=on
    expect(!normal.open() && normal.close() && writes.isEmpty(),"pre-existing route untouched")
    state=""
    expect(!normal.open() && writes.isEmpty(),"unrecognized readback rejected")
    state=off
    expect(normal.open() && state==on && !normal.open(),"one activation")
    expect(normal.healthy(), "activation read back")
    state=off
    expect(!normal.healthy(), "external reset detected")
    state=on
    expect(normal.close() && normal.close() && state==off && writes==listOf(on,off),"idempotent rollback")
    val denied=A10Bridge({true},{off},{throw SecurityException()})
    expect(!denied.open() && !denied.close(),"denied writes reported")
    val ignored=A10Bridge({true},{off},{})
    expect(!ignored.open() && ignored.close(),"silent setter failure detected")
    val dropped=A10Bridge({active},{state},{state=it;active=false})
    expect(!dropped.open() && state==off,"hangup during activation")
    var n=0
    val transient=A10Bridge({true},{state},{if(it==on || ++n>=2) state=it})
    expect(transient.open() && transient.close() && state==off && n==2,"retry a failed restoration")
    val stuck=A10Bridge({true},{state},{if(it==on)state=on})
    expect(stuck.open() && !stuck.close(),"persistent restore failure surfaced")
    val profile=DeviceProfile.a10Cvh1()
    expect(profile.a10Bridge && !profile.requireSpeakerMode && !profile.silenceFallback &&
        profile.incallMusicParam.isEmpty() && profile.rootPcm==null &&
        profile.mixerSetupCmd.isEmpty() && profile.voiceDownlinkWorks,"A10 profile avoids generic speaker and mixer setup")
    expect(!DeviceProfile.genericExynos().a10Bridge && DeviceProfile.genericExynos().requireSpeakerMode,"generic profile unchanged")
    println("$cases checks passed")
}

@Test fun cleanupDuringOpen() {
    var active=true
    var flag=A10Bridge.KEY+"=false"
    val b=A10Bridge({active},{flag},{flag=it; if (it.endsWith("=true")) active=false})
    check(!b.open() && !b.healthy() && flag.endsWith("=false"))
}

private class Rig {
    val events = mutableListOf<String>()
    var call = true
    var recording = false
    var failStart = false
    var failRelease = false
    var loseCallOnStart = false
    var flag = false
    var onRead: () -> Unit = {}
    private val route = A10Bridge({call}, {A10Bridge.KEY + "=" + flag}, {
        check(!recording) { "HAL changed under a live reader" }
        flag = it.endsWith("=true")
        events.add(if (flag) "route on" else "route off")
    })
    val gate = A10CaptureGate(route, { !recording }, {
        check(flag)
        events.add("start")
        recording = true
        if (loseCallOnStart) call = false
        !failStart
    }, {
        events.add("release")
        if (failRelease) error("release refused")
        recording = false
    }, { frame, offset ->
        check(flag && recording)
        events.add("read")
        onRead()
        frame.size - offset
    })
}

@Test fun orderedRouteAndCapture() {
    val r = Rig()
    val frame = ByteArray(640)
    check(!DeviceProfile.a10Cvh1().primeCaptureBeforePlayback)
    check(r.gate.read(frame, 0) == 0 && r.events.isEmpty())
    check(r.gate.start() && !r.gate.start())
    check(r.gate.read(frame, 80) == 560)
    check(r.gate.close() && r.gate.close())
    check(r.gate.read(frame, 0) < 0 && !r.gate.start())
    check(r.events == listOf("route on","start","read","release","route off"))
}

@Test fun earlyStopDoesNotActivate() {
    val r = Rig()
    check(r.gate.close() && !r.gate.start())
    check(r.events == listOf("release"))
    val live = Rig()
    live.recording = true
    check(!live.gate.start() && live.events == listOf("release"))
}

@Test fun failedStartAndHangupReleaseBeforeRollback() {
    for (hangup in listOf(false,true)) {
        val r = Rig()
        r.failStart = !hangup
        r.loseCallOnStart = hangup
        check(!r.gate.start() && !r.flag && !r.recording)
        check(r.events == listOf("route on","start","release","route off"))
    }
}

@Test fun failedReleaseDefersRouteChange() {
    val r = Rig()
    check(r.gate.start())
    r.failRelease = true
    check(!r.gate.close() && r.flag && r.recording && r.gate.read(ByteArray(2),0) < 0)
    r.failRelease = false
    check(r.gate.close() && !r.flag && !r.recording)
}

@Test fun stopWaitsForOutstandingRead() {
    val r = Rig()
    val entered = java.util.concurrent.CountDownLatch(1)
    val leave = java.util.concurrent.CountDownLatch(1)
    val stopping = java.util.concurrent.CountDownLatch(1)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
    val seconds = java.util.concurrent.TimeUnit.SECONDS
    try {
        check(r.gate.start())
        r.onRead = { entered.countDown(); check(leave.await(3,seconds)) }
        val read = pool.submit<Int> { r.gate.read(ByteArray(4),0) }
        check(entered.await(2,seconds))
        val stop = pool.submit<Boolean> { stopping.countDown(); r.gate.close() }
        check(stopping.await(2,seconds))
        check(!stop.isDone && r.flag && r.recording)
        leave.countDown()
        check(read.get(2,seconds) == 4 && stop.get(2,seconds))
        check(r.events == listOf("route on","start","read","release","route off"))
    } finally { leave.countDown(); pool.shutdownNow() }
}
}

class A10MediaTest {
    private class Rig(var level: Int = 3) {
        var active = true
        var on = false
        var saved: Int? = null
        var maximum = 15
        var denySave = false
        var refuseRestore = false
        var loseCall = false
        var failWrite = false
        var clamp = false
        val events = mutableListOf<String>()
        fun media() = A10Media({maximum}, {level}, {
            if (it != 15 && refuseRestore) error("restore denied")
            events.add("set $it")
            level = if (clamp && it == 15) 8 else it
            if (it == 15 && loseCall) active = false
            if (it == 15 && failWrite) error("late write failure")
        }, {saved}, {
            if (denySave) false else { saved = it; true }
        })
        val route = A10Bridge({active}, {A10Bridge.KEY+"="+on}, {
            on = it.endsWith("=true")
            events.add("route $on")
        })
        val gate = A10CaptureGate(route, {true}, {true}, {events.add("release")}, {_,_->0}, media())
    }

    @Test fun onlyAfterReadyAndRestoreExactlyOnce() {
        for (v in 0..15) {
            val r = Rig(v)
            check(!r.gate.enableMedia() && r.events.isEmpty())
            check(r.gate.start() && r.level == v && r.saved == null)
            check(r.gate.enableMedia() && r.level == 15)
            check(r.gate.close() && r.gate.close() && !r.gate.enableMedia())
            check(r.saved == null && r.level == v)
            val writes = if (v == 15) emptyList() else listOf("set 15","set $v")
            check(r.events == listOf("route true") + writes + listOf("release","route false"))
        }
    }

    @Test fun maximumNeedsVerifiedReadbackAndExistingVolumeIsRespected() {
        val r = Rig(14)
        check(r.gate.start() && r.level == 14)
        check(r.gate.enableMedia() && r.level == 15 && r.saved == 14)
        r.active = false
        check(!r.route.healthy() && r.gate.close())
        check(r.level == 14 && r.saved == null && !r.on)
    }

    @Test fun earlyHangupAndLostRouteNeverRaiseVolume() {
        val r = Rig()
        check(r.gate.start())
        r.active = false
        check(!r.gate.enableMedia() && r.gate.close())
        check(r.level == 3 && r.events.none { it.startsWith("set") })
    }

    @Test fun failureAfterWriteRollsBackBeforeRelease() {
        for (i in 0..2) {
            val r = Rig(6)
            r.failWrite = i == 0
            r.loseCall = i == 1
            r.clamp = i == 2
            check(r.gate.start() && !r.gate.enableMedia())
            check(!r.on && r.level == 6 && r.saved == null)
            check(r.events.takeLast(3) == listOf("set 6","release","route false"))
        }
    }

    @Test fun noWriteWithoutReliableSnapshot() {
        for (i in 0..2) {
            val r = Rig()
            if (i == 0) r.maximum = 25
            if (i == 1) r.denySave = true
            if (i == 2) r.saved = 7
            check(r.gate.start() && !r.gate.enableMedia())
            check(!r.on && r.events.none { it.startsWith("set") })
            if (i == 2) check(r.saved == 7)
        }
    }

    @Test fun restoreFailureStillClosesRouteAndRecoversOnRestart() {
        val r = Rig(4)
        check(r.gate.start() && r.gate.enableMedia())
        r.refuseRestore = true
        check(!r.gate.close() && !r.on && r.saved == 4)
        r.refuseRestore = false
        check(r.media().recover() && r.level == 4 && r.saved == null)
        check(r.media().recover() && r.events.count { it == "set 4" } == 1)
    }
}
