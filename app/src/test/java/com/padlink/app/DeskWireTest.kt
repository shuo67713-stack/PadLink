package com.padlink.app

import com.padlink.app.extend.BitrateController
import com.padlink.app.extend.DeskChoice
import com.padlink.app.extend.DeskInvite
import com.padlink.app.extend.DeskProfile
import com.padlink.app.extend.DeskQuality
import com.padlink.app.extend.DeskTuning
import com.padlink.app.extend.DeskWire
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

        // Old PLD1 magic must be rejected.
        val oldMagic = ByteArrayOutputStream().also {
            DataOutputStream(it).apply { writeInt(0x504c4431); writeByte(1) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.readOffer(DataInputStream(oldMagic.toByteArray().inputStream()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DeskWire.readChoice(DataInputStream(oldMagic.toByteArray().inputStream()))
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
}
