package com.tontonyuta.yoloaicam

import org.junit.Assert.assertEquals
import org.junit.Test

class DahuaDvripPtzTest {

    @Test
    fun ptzPacket_encodesCommandChannelActionAndStop() {
        val moveLeft = DvripCodec.ptzPacket(channel = 0, action = DvripCodec.directionToAction(PtzDirection.LEFT), speed = 5, stop = false)
        assertEquals(0x12, moveLeft[0].toInt() and 0xff)
        assertEquals(0, moveLeft[8].toInt())
        assertEquals(2, moveLeft[10].toInt())
        assertEquals(5, moveLeft[12].toInt())

        val stopLeft = DvripCodec.ptzPacket(channel = 0, action = DvripCodec.directionToAction(PtzDirection.LEFT), speed = 0, stop = true)
        assertEquals(1, stopLeft[8].toInt())
    }
}
