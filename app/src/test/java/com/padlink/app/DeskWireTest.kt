package com.padlink.app

import com.padlink.app.extend.DeskInvite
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
}
