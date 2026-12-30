package com.navil.android.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MiBandProtocolEventTest {

    @Test
    fun parsesCommandHelloVisibilityAndAckEvents() {
        assertEquals(
            MiBandSppClient.BandProtocolEvent.Command("cycle_zoom"),
            MiBandSppClient.parseBandProtocolEvent("""{"type":"cmd","action":"cycle_zoom"}""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.Hello(192, 490, "0.9.45"),
            MiBandSppClient.parseBandProtocolEvent("""{"type":"hi","w":192,"h":490,"ver":"0.9.45"}""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.Hello(212, 520, "1.0.0"),
            MiBandSppClient.parseBandProtocolEvent("""prefix{"type":"hi","w":212,"h":520,"ver":"1.0.0"}suffix""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.Visibility(false),
            MiBandSppClient.parseBandProtocolEvent("""{"type":"vis","on":false}""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.FrameAck(7, false, listOf(1, 3)),
            MiBandSppClient.parseBandProtocolEvent("""{"type":"ack","id":7,"ok":false,"miss":[1,3]}""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.FrameAck(8, true, emptyList()),
            MiBandSppClient.parseBandProtocolEvent("""{"type":"ack","id":8,"ok":true}""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.Pan(40, -25),
            MiBandSppClient.parseBandProtocolEvent("""{"type":"pan","dx":40,"dy":-25}""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.Pan(240, -240),
            MiBandSppClient.parseBandProtocolEvent("""{"type":"pan","dx":999,"dy":-999}""".toByteArray())
        )
        assertEquals(
            MiBandSppClient.BandProtocolEvent.Recenter,
            MiBandSppClient.parseBandProtocolEvent("""{"type":"recenter"}""".toByteArray())
        )
        assertNull(MiBandSppClient.parseBandProtocolEvent("""{"type":"unknown"}""".toByteArray()))
        assertNull(MiBandSppClient.parseBandProtocolEvent("not json".toByteArray()))
    }
}
