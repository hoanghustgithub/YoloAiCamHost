package com.tontonyuta.yoloaicam

import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramNotifierTest {

    @Test
    fun buildCaption_summarizesDetectedObjects() {
        val detections = listOf(
            Detection(0.1f, 0.1f, 0.5f, 0.8f, 0.9f, 0, "person"),
            Detection(0.2f, 0.2f, 0.6f, 0.9f, 0.8f, 0, "person"),
            Detection(0.5f, 0.5f, 0.9f, 0.9f, 0.7f, 67, "cell phone")
        )
        val caption = TelegramFormatter.buildCaption(detections, "03:35:00 27/11/2026")
        assertTrue(caption.contains("person: 2"))
        assertTrue(caption.contains("cell phone: 1"))
        assertTrue(caption.contains("03:35:00 27/11/2026"))
    }

    @Test
    fun buildMultipartPhotoPayload_containsChatIdCaptionAndJpegBytes() {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val payload = TelegramFormatter.buildMultipartPhotoPayload(
            boundary = "testbound",
            chatId = "123456",
            caption = "Test alert",
            jpegBytes = fakeJpeg
        )
        val text = payload.toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("name=\"chat_id\""))
        assertTrue(text.contains("123456"))
        assertTrue(text.contains("name=\"caption\""))
        assertTrue(text.contains("Test alert"))
        assertTrue(text.contains("filename=\"alert.jpg\""))
    }
}
