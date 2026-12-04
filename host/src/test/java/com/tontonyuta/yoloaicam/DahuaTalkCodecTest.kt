package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DahuaTalkCodecTest {
    @Test
    fun downsamples16kPcmTo8kG711() {
        val pcm16k = ByteArray(64) // 32 samples at 16kHz -> 16 bytes at 8kHz
        val alaw = G711Codec.encode16kPcmToG711(pcm16k, payloadType = 8)
        val ulaw = G711Codec.encode16kPcmToG711(pcm16k, payloadType = 0)
        assertEquals(16, alaw.size)
        assertEquals(16, ulaw.size)
    }

    @Test
    fun parsesOnvifBackchannelTrackFromDahuaSdp() {
        val sdp = """
            v=0
            o=- 1 1 IN IP4 192.168.1.161
            m=video 0 RTP/AVP 96
            a=control:trackID=0
            m=audio 0 RTP/AVP 8
            a=rtpmap:8 PCMA/8000
            a=recvonly
            a=control:trackID=1
            m=audio 0 RTP/AVP 8 0
            a=rtpmap:8 PCMA/8000
            a=sendonly
            a=control:trackID=2
        """.trimIndent()
        val info = RtspBackchannelParser.parseBackchannelTrack(
            sdp,
            "rtsp://192.168.1.161:554/cam/realmonitor?channel=1&subtype=1"
        )
        assertNotNull(info)
        assertEquals(8, info!!.payloadType)
        assertEquals("rtsp://192.168.1.161:554/cam/realmonitor?channel=1&subtype=1/trackID=2", info.controlUrl)
    }

    @Test
    fun returnsNullWhenNoSendonlyAudioSectionExists() {
        val sdp = """
            v=0
            m=video 0 RTP/AVP 96
            a=control:trackID=0
            m=audio 0 RTP/AVP 8
            a=recvonly
            a=control:trackID=1
        """.trimIndent()
        assertNull(RtspBackchannelParser.parseBackchannelTrack(sdp, "rtsp://192.168.1.161:554/cam"))
    }
}
