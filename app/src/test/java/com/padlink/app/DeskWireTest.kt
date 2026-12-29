package com.padlink.app

import com.padlink.app.extend.BitrateController
import com.padlink.app.extend.DeskChoice
import com.padlink.app.extend.DeskInvite
import com.padlink.app.extend.DeskPointerController
import com.padlink.app.extend.DeskProfile
import com.padlink.app.extend.DeskQuality
import com.padlink.app.extend.DeskTaskSelector
import com.padlink.app.extend.DeskTuning
import com.padlink.app.extend.DeskWire
import com.padlink.app.extend.EvdevEventDecoder
import com.padlink.app.extend.EvdevHotkeyEngine
import com.padlink.app.extend.EvdevHotkeyState
import com.padlink.app.extend.RootTaskSnapshot
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.padlink.app.protocol.PointerMotionProcessor
import java.io.*
import org.junit.Assert.*
import org.junit.Test

class DeskWireTest {
    @Test fun invitationRoundTrip() {
        val invite = DeskInvite(listOf("192.168.1.3","10.0.0.5"),32100,ByteArray(32){it.toByte()},ByteArray(32){42})
        val raw = invite.encode()
        assertEquals(raw, DeskInvite.parse(raw)!!.encode())
        for (bad in listOf("localhost","127.0.0.1","1.1.1.256","1.1.1.1:80")) assertNull(DeskInvite.parse(raw.replace(invite.ips.first(),bad)))
        assertNull(DeskInvite.parse(raw.dropLast(2)))
        assertNull(DeskInvite.parse(raw.replace("32100","0")))
    }

    @Test fun rateCaps() {
        assertEquals(listOf(0,60,60,90,90,120,120),listOf(59,60,89,90,119,120,144).map(DeskWire::rate))
        assertThrows(IllegalArgumentException::class.java) { DeskWire.readRate(DataInputStream(byteArrayOf(119).inputStream())) }
    }

    @Test fun mixedStream() {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        repeat(120) {
            out.writeInt(DeskWire.PING)
            DeskWire.video(out,ByteArray(4096){ it.toByte() },it*8333L,if(it==0) 2 else 0)
            DeskWire.cursor(out,.5f,1f)
        }
        val input = DataInputStream(bytes.toByteArray().inputStream())
        var frames = 0; var cursors = 0
        repeat(360) {
            DeskWire.receive(input,{ data,pts,flags ->
                assertEquals(frames*8333L,pts); assertEquals(if(frames==0) 2 else 0, flags)
                assertArrayEquals(ByteArray(4096){it.toByte()},data); frames++
            },{ x,y -> assertEquals(.5f,x,0f); assertEquals(1f,y,0f); cursors++ })
        }
        assertEquals(120, frames); assertEquals(120,cursors); assertEquals(-1,input.read())
    }

    @Test fun rejectInvalidPackets() {
        fun receive(size: Int) {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).apply { writeInt(size); writeFloat(Float.NaN); writeFloat(0f) }
            DeskWire.receive(DataInputStream(bytes.toByteArray().inputStream()),{_,_,_->fail()},{_,_->fail()})
        }
        for (size in listOf(-2,0,DeskWire.MAX_FRAME+1)) assertThrows(IllegalArgumentException::class.java) { receive(size) }
        assertThrows(EOFException::class.java) { receive(42) }
    }

    @Test fun candidateGeometriesFor7By5And16By10Tablets() {
        val pad = DeskTuning.candidateGeometries(3000, 2120, 320)
        assertEquals(Triple(3000, 2120, 320), pad[0])
        assertEquals(2992, pad[1].first)
        assertEquals(2112, pad[1].second)
        assertTrue(pad.any { it.first == 2560 && it.second == 1808 })
        assertTrue(pad.any { it.first == 2240 && it.second == 1584 })
        assertTrue(pad.any { it.first == 1920 && it.second == 1360 })
        assertTrue(pad.any { it.first == 1920 && it.second == 1200 })
        assertTrue(pad.size <= 6)
        assertTrue(pad.all { (w, h, dpi) -> w in 640..3840 && w % 2 == 0 && h in 480..2400 && h % 2 == 0 && dpi in 120..640 })

        val aligned = DeskTuning.candidateGeometries(3392, 2400, 320)
        assertEquals(1, aligned.count { it.first == 3392 && it.second == 2400 })
        assertEquals(Triple(3392, 2400, 320), aligned.first())

        val fhd = DeskTuning.candidateGeometries(1920, 1200, 240)
        assertEquals(listOf(Triple(1920, 1200, 240)), fhd)

        val portrait = DeskTuning.candidateGeometries(2120, 3000, 320)
        assertEquals(pad, portrait)

        val tiny = DeskTuning.candidateGeometries(320, 240, 120)
        assertEquals(listOf(Triple(1920, 1200, 240)), tiny)
    }

    @Test fun offerAndChoiceRoundTripAndValidation() {
        val offers = listOf(
            DeskProfile(3000, 2120, 320, 60, 120),
            DeskProfile(2240, 1584, 238, 120, 120),
            DeskProfile(1920, 1200, 204, 120, 120)
        )
        val offerBytes = ByteArrayOutputStream()
        DeskWire.writeOffer(DataOutputStream(offerBytes), offers)
        assertEquals(offers, DeskWire.readOffer(DataInputStream(offerBytes.toByteArray().inputStream())))

        for (choice in listOf(
            DeskChoice(3000, 2120, 120, hevc = true, fullRange = true),
            DeskChoice(1920, 1200, 60, hevc = false, fullRange = false)
        )) {
            val choiceBytes = ByteArrayOutputStream()
            DeskWire.writeChoice(DataOutputStream(choiceBytes), choice)
            assertEquals(choice, DeskWire.readChoice(DataInputStream(choiceBytes.toByteArray().inputStream())))
        }

        // Old PLD1 and PLD2 magics must be rejected.
        for (old in listOf(0x504c4431, 0x504c4432)) {
            val oldMagic = ByteArrayOutputStream().also {
                DataOutputStream(it).apply { writeInt(old); writeByte(1) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                DeskWire.readOffer(DataInputStream(oldMagic.toByteArray().inputStream()))
            }
            assertThrows(IllegalArgumentException::class.java) {
                DeskWire.readChoice(DataInputStream(oldMagic.toByteArray().inputStream()))
            }
        }

        // Odd / out-of-range dimensions and zero-rate profiles must be rejected.
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.writeOffer(DataOutputStream(ByteArrayOutputStream()), listOf(DeskProfile(1921, 1200, 240, 60, 60)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.writeOffer(DataOutputStream(ByteArrayOutputStream()), listOf(DeskProfile(4000, 2400, 240, 60, 60)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.writeOffer(DataOutputStream(ByteArrayOutputStream()), listOf(DeskProfile(1920, 1200, 240, 0, 0)))
        }

        // Unknown choice flag bits must be rejected.
        val badFlags = ByteArrayOutputStream().also {
            DataOutputStream(it).apply {
                writeInt(DeskWire.MAGIC)
                writeShort(1920)
                writeShort(1200)
                writeByte(60)
                writeByte(0x04)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.readChoice(DataInputStream(badFlags.toByteArray().inputStream()))
        }
    }

    @Test fun attemptPlanningByQualityPreset() {
        val profiles = listOf(
            DeskProfile(3000, 2120, 320, 60, 60),
            DeskProfile(2240, 1584, 238, 120, 120),
            DeskProfile(1920, 1360, 204, 120, 120),
            DeskProfile(1920, 1200, 204, 120, 120)
        )

        val sharp = DeskTuning.planAttempts(profiles, 120, DeskQuality.SHARP)
        assertEquals(3000 to 60, sharp[0].first.width to sharp[0].second)
        assertEquals(2240 to 120, sharp[1].first.width to sharp[1].second)
        assertEquals(2240 to 90, sharp[2].first.width to sharp[2].second)

        val balanced = DeskTuning.planAttempts(profiles, 120, DeskQuality.BALANCED)
        assertEquals(2240 to 120, balanced[0].first.width to balanced[0].second)
        assertEquals(1920 to 120, balanced[1].first.width to balanced[1].second)
        assertEquals(1360, balanced[1].first.height)
        assertEquals(1920 to 120, balanced[2].first.width to balanced[2].second)
        assertEquals(1200, balanced[2].first.height)
        assertTrue(balanced.takeWhile { it.second == 120 }.isNotEmpty())
        assertTrue(balanced.indexOfFirst { it.second == 90 } > balanced.indexOfLast { it.second == 120 })

        val smooth = DeskTuning.planAttempts(profiles, 120, DeskQuality.SMOOTH)
        assertTrue(smooth.all { maxOf(it.first.width, it.first.height) <= 1920 })
        assertEquals(1920 to 1360, smooth[0].first.width to smooth[0].first.height)
        assertEquals(120, smooth[0].second)
        assertEquals(1920 to 1200, smooth[1].first.width to smooth[1].first.height)
    }

    @Test fun bitrateScalingAndCongestionBackoff() {
        val base1080 = DeskTuning.targetBitrate(1920, 1200, 60, hevc = true, DeskQuality.SHARP)
        val high3k = DeskTuning.targetBitrate(3000, 2120, 60, hevc = true, DeskQuality.SHARP)
        val high3k120 = DeskTuning.targetBitrate(3000, 2120, 120, hevc = true, DeskQuality.SHARP)
        val avc3k = DeskTuning.targetBitrate(3000, 2120, 60, hevc = false, DeskQuality.SHARP)
        val bal3k = DeskTuning.targetBitrate(3000, 2120, 60, hevc = true, DeskQuality.BALANCED)
        val smooth1080 = DeskTuning.targetBitrate(1920, 1200, 60, hevc = true, DeskQuality.SMOOTH)

        assertTrue(high3k > base1080)
        assertTrue(high3k120 >= high3k)
        assertTrue(avc3k > high3k)
        assertTrue(high3k > bal3k)
        assertTrue(base1080 > smooth1080)
        assertTrue(high3k120 <= DeskQuality.SHARP.hevcCapMbps * 1_000_000)
        assertTrue(DeskTuning.targetBitrate(3000, 2120, 120, hevc = false, DeskQuality.SHARP) <= DeskQuality.SHARP.avcCapMbps * 1_000_000)

        val ctl = BitrateController(initialBps = 50_000_000)
        // Single slow spike must not step down.
        assertNull(ctl.onFrameSent(40, 1_000))
        assertNull(ctl.onFrameSent(5, 1_016))
        // Three consecutive slow writes step down by 20%.
        assertNull(ctl.onFrameSent(30, 2_000))
        assertNull(ctl.onFrameSent(35, 2_016))
        assertEquals(40_000_000, ctl.onFrameSent(40, 2_032))
        // Cooldown suppresses immediate second drop.
        assertNull(ctl.onFrameSent(40, 2_500))
        assertNull(ctl.onFrameSent(40, 2_600))
        assertNull(ctl.onFrameSent(40, 2_700))
        // Once cooldown expires, continued slow write drops again without discarding streak.
        assertEquals(32_000_000, ctl.onFrameSent(40, 4_000))

        // Sustained fast writes for >= 6s gradually recover without exceeding maxBps.
        assertNull(ctl.onFrameSent(3, 5_000))
        assertNull(ctl.onFrameSent(4, 10_000))
        assertEquals(35_840_000, ctl.onFrameSent(3, 11_000))
        var t = 11_000L
        repeat(10) {
            t += 7_000L
            ctl.onFrameSent(2, t)
            t += 7_000L
            ctl.onFrameSent(2, t)
        }
        assertEquals(50_000_000, ctl.currentBps)
    }

    @Test fun dedicatedCursorChannelRoundTripAndValidation() {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeInt(DeskWire.PING)
        DeskWire.cursor(out, 0.25f, 0.75f)
        DeskWire.cursor(out, -1f, -1f)
        val input = DataInputStream(bytes.toByteArray().inputStream())
        val got = mutableListOf<Pair<Float, Float>>()
        repeat(3) { DeskWire.readCursorOrPing(input) { x, y -> got += x to y } }
        assertEquals(listOf(0.25f to 0.75f, -1f to -1f), got)

        val badPacket = ByteArrayOutputStream().also {
            DataOutputStream(it).apply { writeInt(16); writeLong(0L) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.readCursorOrPing(DataInputStream(badPacket.toByteArray().inputStream())) { _, _ -> fail() }
        }

        val badCoord = ByteArrayOutputStream().also {
            DataOutputStream(it).apply { writeInt(DeskWire.CURSOR); writeFloat(1.5f); writeFloat(0.2f) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.readCursorOrPing(DataInputStream(badCoord.toByteArray().inputStream())) { _, _ -> fail() }
        }
    }

    @Test fun deskPointerControllerSmoothnessAntiBounceDragAndTouchpad() {
        val ctl = DeskPointerController()
        // Leave host via RIGHT edge -> enter virtual display LEFT edge with inset.
        val (nx0, ny0) = ctl.enter(
            left = false,
            yRatio = 0.5f,
            width = 2240,
            height = 1584,
            pixelPerCount = 2.0f,
            sensitivity = 1.5f,
            naturalScroll = false,
            nowMs = 1000L
        )
        assertTrue(nx0 > 0f && nx0 < 0.02f)
        assertEquals(0.5f, ny0, 0.01f)

        // Immediate jitter back left during 120ms anti-bounce guard must NOT return.
        val bounce = ctl.onRelativeMove(rawDx = -40f, rawDy = 0f, buttons = 0, nowMs = 1050L)
        assertNotNull(bounce)
        assertFalse(bounce!!.returned)
        assertEquals(0f, bounce.nx, 0.0001f)

        // DPI + sensitivity scaling (2.0 * 1.5 = 3.0x): moving +100 counts -> ~+300px.
        val moveIn = ctl.onRelativeMove(rawDx = 100f, rawDy = 20f, buttons = 0, nowMs = 1060L)
        assertNotNull(moveIn)
        assertFalse(moveIn!!.returned)
        assertTrue(moveIn.cursorMoved)
        assertTrue(moveIn.nx > 0.12f)

        // Dragging past left edge (button held) must clamp, NEVER return.
        val dragBack = ctl.onRelativeMove(rawDx = -500f, rawDy = 0f, buttons = 1, nowMs = 1200L)
        assertNotNull(dragBack)
        assertFalse(dragBack!!.returned)
        assertEquals(0f, dragBack.nx, 0.0001f)

        // Release and push deliberately past threshold -> returns cleanly.
        assertNotNull(ctl.onButtonsOnly(0))
        val returned = ctl.onRelativeMove(rawDx = -20f, rawDy = 0f, buttons = 0, nowMs = 1220L)
        assertNotNull(returned)
        assertTrue(returned!!.returned)
        assertFalse(ctl.isActive)

        // Symmetric LEFT exit -> enter RIGHT edge, unlock early after moving inside, and touchpad 2-finger scroll.
        val (rx0, _) = ctl.enter(
            left = true,
            yRatio = 0.25f,
            width = 2240,
            height = 1584,
            pixelPerCount = 1.5f,
            sensitivity = 1.0f,
            naturalScroll = false,
            nowMs = 2000L
        )
        assertTrue(rx0 < 1f && rx0 > 0.98f)
        // Touchpad landing must not jump.
        assertNull(ctl.onTouchpadSingleDown(0, 1200f, 600f, 0))
        val tpMove = ctl.onTouchpadSingleMove(0, 1140f, 610f, PointerMotionProcessor.computeTouchpadScale(2400f), 0, 2020L)
        assertNotNull(tpMove)
        assertFalse(tpMove!!.returned)
        assertTrue(tpMove.nx < rx0)
        // Two-finger scroll works without cursor jump.
        assertNull(ctl.onTouchpadTwoFingerMove(600f, 500f, 0.05f, 0))
        val tpScroll = ctl.onTouchpadTwoFingerMove(600f, 460f, 0.05f, 0)
        assertNotNull(tpScroll)
        assertEquals(-2f, tpScroll!!.vScroll, 0.001f)
        // Deliberate push right crosses back even before 120ms guard once cursor left entry zone.
        val returnRight = ctl.onRelativeMove(rawDx = 120f, rawDy = 0f, buttons = 0, nowMs = 2040L)
        assertNotNull(returnRight)
        assertTrue(returnRight!!.returned)
    }

    @Test fun deskCaptureActivityIsTaskIsolated() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).firstOrNull { it.exists() }
        assertNotNull(manifestFile)
        val xml = manifestFile!!.readText()
        val block = Regex("<activity[^>]*android:name=\"\\.extend\\.DeskCaptureActivity\"[^>]*/>", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(xml)?.value
        assertNotNull("DeskCaptureActivity declaration must exist in AndroidManifest.xml", block)
        assertTrue(block!!.contains("android:launchMode=\"singleInstance\""))
        assertTrue(block.contains("android:taskAffinity=\"\""))
        assertTrue(block.contains("android:excludeFromRecents=\"true\""))
        assertTrue(block.contains("android:autoRemoveFromRecents=\"true\""))
        assertTrue(block.contains("android:theme=\"@style/Theme.PadLink.Transparent\""))
    }

    @Test fun captureActivitiesHandleSingleInstanceReentryAndPeriodicRetry() {
        fun locate(rel: String): File = listOf(File(rel), File("app/$rel")).first { it.exists() }
        val deskActivity = locate("src/main/java/com/padlink/app/extend/DeskCaptureActivity.kt").readText()
        assertTrue(
            "DeskCaptureActivity must override onNewIntent for singleInstance re-entry",
            deskActivity.contains("override fun onNewIntent(")
        )
        val retryFiles = listOf(
            "src/main/java/com/padlink/app/extend/DeskCapture.kt",
            "src/main/java/com/padlink/app/extend/DeskCaptureActivity.kt",
            "src/main/java/com/padlink/app/host/HostCaptureOverlay.kt",
            "src/main/java/com/padlink/app/host/HostControlActivity.kt"
        )
        for (rel in retryFiles) {
            val src = locate(rel).readText()
            assertTrue(
                "$rel must reschedule capture retry runnable periodically while awaiting capture",
                src.contains("postDelayed(this, CAPTURE_RETRY_MS)")
            )
        }
    }

    @Test fun deskTaskSelectorPrioritizesFreeformAndHandlesUnfocusedVirtualDisplay() {
        val selfPkg = "com.padlink.app"
        val home = RootTaskSnapshot(
            rootTaskId = 1,
            displayId = 0,
            visible = true,
            isFocused = false,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_FULLSCREEN,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_HOME,
            topPackage = "com.custom.launcher",
            basePackage = "com.custom.launcher",
            childTaskIds = intArrayOf(1),
            childPackages = listOf("com.custom.launcher"),
            zOrder = 0
        )
        val selfRoot = RootTaskSnapshot(
            rootTaskId = 2,
            displayId = 0,
            visible = true,
            isFocused = true,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_FULLSCREEN,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_STANDARD,
            topPackage = selfPkg,
            basePackage = selfPkg,
            childTaskIds = intArrayOf(2),
            childPackages = listOf(selfPkg),
            zOrder = 1
        )
        val pip = RootTaskSnapshot(
            rootTaskId = 3,
            displayId = 0,
            visible = true,
            isFocused = false,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_PINNED,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_STANDARD,
            topPackage = "com.video.pip",
            basePackage = "com.video.pip",
            childTaskIds = intArrayOf(3),
            childPackages = listOf("com.video.pip"),
            zOrder = 2
        )
        val splitRoot = RootTaskSnapshot(
            rootTaskId = 4,
            displayId = 0,
            visible = true,
            isFocused = true,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_MULTI_WINDOW,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_STANDARD,
            topPackage = "com.split.a",
            basePackage = "com.split.b",
            childTaskIds = intArrayOf(40, 41),
            childPackages = listOf("com.split.a", "com.split.b"),
            zOrder = 3
        )
        val bgFullscreen = RootTaskSnapshot(
            rootTaskId = 5,
            displayId = 0,
            visible = true,
            isFocused = true,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_FULLSCREEN,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_STANDARD,
            topPackage = "com.browser.app",
            basePackage = "com.browser.app",
            childTaskIds = intArrayOf(50),
            childPackages = listOf("com.browser.app"),
            zOrder = 4
        )
        val colorOsFreeform = RootTaskSnapshot(
            rootTaskId = 6,
            displayId = 0,
            visible = true,
            isFocused = false,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_FREEFORM,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_STANDARD,
            topPackage = "com.notes.app",
            basePackage = "com.notes.app",
            childTaskIds = intArrayOf(60),
            childPackages = listOf("com.notes.app"),
            zOrder = 5
        )
        // Secondary display unfocused visible task (regression for dsh-Go #3264).
        val secondaryUnfocused = RootTaskSnapshot(
            rootTaskId = 7,
            displayId = 9,
            visible = true,
            isFocused = false,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_FULLSCREEN,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_STANDARD,
            topPackage = "com.sub.activity",
            basePackage = "com.chat.app",
            childTaskIds = IntArray(0),
            childPackages = listOf("com.chat.app"),
            zOrder = 6
        )
        // Same-package multi-activity task root must still be movable by selectByPackage.
        val multiChildSamePkg = RootTaskSnapshot(
            rootTaskId = 8,
            displayId = 0,
            visible = true,
            isFocused = false,
            windowingMode = DeskTaskSelector.WINDOWING_MODE_FREEFORM,
            activityType = DeskTaskSelector.ACTIVITY_TYPE_STANDARD,
            topPackage = "com.docs.app",
            basePackage = "com.docs.app",
            childTaskIds = intArrayOf(80, 81),
            childPackages = listOf("com.docs.app", "com.docs.app"),
            zOrder = 7
        )

        val roots = listOf(home, selfRoot, pip, splitRoot, bgFullscreen, colorOsFreeform, secondaryUnfocused, multiChildSamePkg)
        val mainPicked = DeskTaskSelector.selectTopMovable(roots, sourceDisplayId = 0, selfPackage = selfPkg)
        assertNotNull(mainPicked)
        assertEquals(6, mainPicked!!.first.rootTaskId)
        assertEquals("com.notes.app", mainPicked.second)

        val secondaryPicked = DeskTaskSelector.selectTopMovable(roots, sourceDisplayId = 9, selfPackage = selfPkg)
        assertNotNull(secondaryPicked)
        assertEquals(7, secondaryPicked!!.first.rootTaskId)
        assertEquals("com.sub.activity", secondaryPicked.second)

        assertEquals(8, DeskTaskSelector.selectByPackage(roots, 0, "com.docs.app")?.rootTaskId)
        assertNull(DeskTaskSelector.selectByPackage(roots, 0, "com.split.a"))
        assertNull(DeskTaskSelector.selectTopMovable(listOf(home, selfRoot, pip, splitRoot), 0, selfPkg))
        assertEquals(7, DeskTaskSelector.selectByPackage(roots, 9, "com.chat.app")?.rootTaskId)
    }

    @Test fun evdevDecoderHandles64Bit32BitPartialAndBatchedReads() {
        fun encode(is64: Boolean, order: ByteOrder, type: Int, code: Int, value: Int): ByteArray {
            val size = if (is64) 24 else 16
            val typeOff = if (is64) 16 else 8
            val buf = ByteBuffer.allocate(size).order(order)
            buf.putShort(typeOff, type.toShort())
            buf.putShort(typeOff + 2, code.toShort())
            buf.putInt(typeOff + 4, value)
            return buf.array()
        }

        // 64-bit batched + split read
        val e1 = encode(true, ByteOrder.LITTLE_ENDIAN, EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_LEFTCTRL, 1)
        val e2 = encode(true, ByteOrder.LITTLE_ENDIAN, EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_RIGHT, 1)
        val combined = e1 + e2
        val dec64 = EvdevEventDecoder(is64Bit = true, byteOrder = ByteOrder.LITTLE_ENDIAN)
        val out64 = ArrayList<Triple<Int, Int, Int>>()
        dec64.accept(combined.copyOfRange(0, 10), 10) { t, c, v -> out64.add(Triple(t, c, v)) }
        assertTrue(out64.isEmpty())
        dec64.accept(combined.copyOfRange(10, 30), 20) { t, c, v -> out64.add(Triple(t, c, v)) }
        assertEquals(1, out64.size)
        assertEquals(Triple(EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_LEFTCTRL, 1), out64[0])
        dec64.accept(combined.copyOfRange(30, combined.size), combined.size - 30) { t, c, v -> out64.add(Triple(t, c, v)) }
        assertEquals(2, out64.size)
        assertEquals(Triple(EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_RIGHT, 1), out64[1])

        // 32-bit batched read
        val b1 = encode(false, ByteOrder.LITTLE_ENDIAN, EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_LEFTALT, 1)
        val b2 = encode(false, ByteOrder.LITTLE_ENDIAN, EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_M, 0)
        val dec32 = EvdevEventDecoder(is64Bit = false, byteOrder = ByteOrder.LITTLE_ENDIAN)
        val out32 = ArrayList<Triple<Int, Int, Int>>()
        val batch32 = b1 + b2
        dec32.accept(batch32, batch32.size) { t, c, v -> out32.add(Triple(t, c, v)) }
        assertEquals(
            listOf(
                Triple(EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_LEFTALT, 1),
                Triple(EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_M, 0)
            ),
            out32
        )
    }

    @Test fun evdevHotkeyStateAndCapabilitiesFilterWork() {
        // Keyboard exposing LCTRL(29) + LALT(56) + M(50) in 64-bit word 0.
        val kbdBits = (1L shl EvdevHotkeyEngine.KEY_LEFTCTRL) or
            (1L shl EvdevHotkeyEngine.KEY_LEFTALT) or
            (1L shl EvdevHotkeyEngine.KEY_M)
        assertTrue(EvdevHotkeyEngine.isKeyboardKeyCapabilities(java.lang.Long.toHexString(kbdBits), 64))

        // Mouse/volume device with only BTN/volume bits in higher words.
        assertFalse(EvdevHotkeyEngine.isKeyboardKeyCapabilities("1000000000000 0 0", 64))
        // 32-bit words: wordIndex 1 holds bits 32..63 (LALT=56, M=50), wordIndex 0 holds 0..31 (LCTRL=29).
        val w1 = (1L shl (EvdevHotkeyEngine.KEY_LEFTALT - 32)) or (1L shl (EvdevHotkeyEngine.KEY_M - 32))
        val w0 = 1L shl EvdevHotkeyEngine.KEY_LEFTCTRL
        assertTrue(
            EvdevHotkeyEngine.isKeyboardKeyCapabilities(
                "${java.lang.Long.toHexString(w1)} ${java.lang.Long.toHexString(w0)}",
                32
            )
        )
        // Arrow keys live in bits 105/106 (word 1 on 64-bit: 106 - 64 = 42).
        val arrowHigh = 1L shl (EvdevHotkeyEngine.KEY_RIGHT - 64)
        val modsLow = (1L shl EvdevHotkeyEngine.KEY_LEFTCTRL) or (1L shl EvdevHotkeyEngine.KEY_LEFTALT)
        assertTrue(
            EvdevHotkeyEngine.isKeyboardKeyCapabilities(
                "${java.lang.Long.toHexString(arrowHigh)} ${java.lang.Long.toHexString(modsLow)}",
                64
            )
        )
        assertFalse(EvdevHotkeyEngine.isKeyboardKeyCapabilities("", 64))
        assertFalse(EvdevHotkeyEngine.isKeyboardKeyCapabilities("not-hex", 64))

        // Hotkey state machine: repeat ignored, cooldown enforced, disconnect clears modifiers.
        val state = EvdevHotkeyState(cooldownMs = 350L)
        assertEquals(0, state.onKeyEvent("kbd1", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_LEFTCTRL, 1, 1000L))
        assertEquals(0, state.onKeyEvent("kbd1", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_LEFTALT, 1, 1005L))
        assertEquals(
            EvdevHotkeyEngine.HOTKEY_FLING_RIGHT,
            state.onKeyEvent("kbd1", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_RIGHT, 1, 1010L)
        )
        // Auto-repeat (value=2) and release (value=0) must never fire.
        assertEquals(0, state.onKeyEvent("kbd1", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_RIGHT, 2, 2000L))
        assertEquals(0, state.onKeyEvent("kbd1", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_RIGHT, 0, 2010L))
        // Within cooldown window -> suppressed.
        assertEquals(0, state.onKeyEvent("kbd1", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_M, 1, 1200L))
        // After cooldown -> fires.
        assertEquals(
            EvdevHotkeyEngine.HOTKEY_FLING_TOGGLE,
            state.onKeyEvent("kbd1", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_M, 1, 1400L)
        )
        // Disconnect clears held modifiers so another device pressing Left does not fire spuriously.
        state.onDeviceRemoved("kbd1")
        assertEquals(0, state.onKeyEvent("kbd2", EvdevHotkeyEngine.EV_KEY, EvdevHotkeyEngine.KEY_LEFT, 1, 3000L))

        // Direction mapping for right-edge and left-edge layouts.
        assertTrue(EvdevHotkeyEngine.resolveFlingDirection(EvdevHotkeyEngine.HOTKEY_FLING_RIGHT, crossingEdgeIsLeft = false, currentlyOnSecondary = false))
        assertFalse(EvdevHotkeyEngine.resolveFlingDirection(EvdevHotkeyEngine.HOTKEY_FLING_LEFT, crossingEdgeIsLeft = false, currentlyOnSecondary = true))
        assertFalse(EvdevHotkeyEngine.resolveFlingDirection(EvdevHotkeyEngine.HOTKEY_FLING_RIGHT, crossingEdgeIsLeft = true, currentlyOnSecondary = true))
        assertTrue(EvdevHotkeyEngine.resolveFlingDirection(EvdevHotkeyEngine.HOTKEY_FLING_LEFT, crossingEdgeIsLeft = true, currentlyOnSecondary = false))
        assertTrue(EvdevHotkeyEngine.resolveFlingDirection(EvdevHotkeyEngine.HOTKEY_FLING_TOGGLE, crossingEdgeIsLeft = false, currentlyOnSecondary = false))
        assertFalse(EvdevHotkeyEngine.resolveFlingDirection(EvdevHotkeyEngine.HOTKEY_FLING_TOGGLE, crossingEdgeIsLeft = false, currentlyOnSecondary = true))
    }

    @Test fun deskCaptureInterceptsFlingShortcutsWithoutBlueLine() {
        fun locate(rel: String): File = listOf(File(rel), File("app/$rel")).first { it.exists() }
        val capture = locate("src/main/java/com/padlink/app/extend/DeskCapture.kt").readText()
        assertTrue(capture.contains("KEYCODE_DPAD_RIGHT"))
        assertTrue(capture.contains("KEYCODE_DPAD_LEFT"))
        assertTrue(capture.contains("KEYCODE_M"))
        val checkedFiles = listOf(
            "src/main/java/com/padlink/app/extend/DeskCapture.kt",
            "src/main/java/com/padlink/app/extend/DeskService.kt",
            "src/main/java/com/padlink/app/extend/DeskActivity.kt",
            "src/main/java/com/padlink/app/extend/DeskTaskSelector.kt",
            "src/main/java/com/padlink/app/extend/EvdevHotkeyEngine.kt",
            "src/main/java/com/padlink/app/extend/EvdevHotkeyMonitor.kt",
            "src/main/java/com/padlink/app/extend/DisplayInput.kt"
        )
        for (rel in checkedFiles) {
            val src = locate(rel).readText()
            assertFalse("$rel must not contain blue line color", src.contains("#AA4D9EFF"))
            assertFalse("$rel must not contain edgeGlow", src.contains("edgeGlow"))
        }
    }

    @Test fun nonEdgeEntryLandsInCenterWithoutReturnGuard() {
        val ctl = DeskPointerController()
        val (nx, ny) = ctl.enter(
            left = false,
            yRatio = 0.2f,
            width = 2240,
            height = 1584,
            pixelPerCount = 2.0f,
            sensitivity = 1.5f,
            naturalScroll = false,
            nowMs = 1000L,
            center = true
        )
        assertEquals(0.5f, nx, 0.01f)
        assertEquals(0.5f, ny, 0.01f)

        // Already outside the entry zone: a deliberate push back must return immediately,
        // even inside the 120ms anti-bounce window that protects edge crossings.
        val returned = ctl.onRelativeMove(rawDx = -500f, rawDy = 0f, buttons = 0, nowMs = 1010L)
        assertNotNull(returned)
        assertTrue(returned!!.returned)
        assertFalse(ctl.isActive)
    }

    @Test fun hotkeyFlingUsesCenteredEntryAndEvdevMonitorRecoversFromOpenFailure() {
        fun locate(rel: String): File = listOf(File(rel), File("app/$rel")).first { it.exists() }

        val capture = locate("src/main/java/com/padlink/app/extend/DeskCapture.kt").readText()
        assertTrue(
            "non-edge entries must land centered",
            capture.contains("input.enter(this@DeskCapture.left, entryY, center = !enteredByEdge)")
        )
        assertTrue(
            "activity tier must use the same centered entry rule",
            capture.contains("input.enter(left, entryY, center = !enteredByEdge)")
        )

        val monitor = locate("src/main/java/com/padlink/app/extend/EvdevHotkeyMonitor.kt").readText()
        assertTrue(
            "a permanently failed open must not blacklist the node forever",
            monitor.contains("MAX_OPEN_ATTEMPTS") && monitor.contains("OPEN_RETRY_BACKOFF_MS")
        )
        assertFalse("dead empty-dir flag must be gone", monitor.contains("emptyDirLogged"))
        assertTrue("close() must be idempotent", monitor.contains("if (closed) return"))
        assertTrue("rescan cadence must stay at 1500ms", monitor.contains("RESCAN_INTERVAL_MS = 1500L"))
    }

    @Test fun aboutLabelFollowsBuildConfigVersionName() {
        fun locate(rel: String): File = listOf(File(rel), File("app/$rel")).first { it.exists() }
        val main = locate("src/main/java/com/padlink/app/MainActivity.kt").readText()
        assertTrue(
            "version label must not be hardcoded",
            main.contains("PadLink v\${BuildConfig.VERSION_NAME}")
        )
        assertFalse("stale hardcoded version must be gone", main.contains("PadLink v3.1.0"))
    }
}
