package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class RecordingPolicyTest {
    @Test
    fun `webm과 mp4만 받고 코덱 표시는 떼어 낸다`() {
        assertThat(RecordingPolicy.contentTypeOf("audio/webm")).isEqualTo("audio/webm")
        assertThat(RecordingPolicy.contentTypeOf("audio/webm;codecs=opus")).isEqualTo("audio/webm")
        assertThat(RecordingPolicy.contentTypeOf("Audio/MP4; codecs=mp4a.40.2")).isEqualTo("audio/mp4")
        assertThat(RecordingPolicy.contentTypeOf("audio/mpeg")).isNull()
        assertThat(RecordingPolicy.contentTypeOf("video/webm")).isNull()
        assertThat(RecordingPolicy.contentTypeOf("")).isNull()
    }

    @Test
    fun `앞부분이 선언한 형식이어야 한다`() {
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
        val mp4 = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".toByteArray()
        assertThat(RecordingPolicy.matchesFormat("audio/webm", webm)).isTrue()
        assertThat(RecordingPolicy.matchesFormat("audio/mp4", mp4)).isTrue()
        assertThat(RecordingPolicy.matchesFormat("audio/webm", mp4)).isFalse()
        assertThat(RecordingPolicy.matchesFormat("audio/mp4", webm)).isFalse()
        assertThat(RecordingPolicy.matchesFormat("audio/webm", byteArrayOf(0x1A))).isFalse()
        assertThat(RecordingPolicy.matchesFormat("audio/mp4", ByteArray(0))).isFalse()
    }

    @Test
    fun `길이는 1초부터 30분까지다`() {
        assertThat(RecordingPolicy.isValidDuration(0)).isFalse()
        assertThat(RecordingPolicy.isValidDuration(1)).isTrue()
        assertThat(RecordingPolicy.isValidDuration(1800)).isTrue()
        assertThat(RecordingPolicy.isValidDuration(1801)).isFalse()
    }

    @Test
    fun `업로드 키는 완료 키와 다른 경로이고 확장자는 형식을 따른다`() {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val key = RecordingPolicy.objectKey("audio/mp4", id)
        assertThat(key).isEqualTo("recordings/$id.mp4")
        assertThat(RecordingPolicy.uploadKey(key)).isEqualTo("recording-uploads/$id.mp4")
        assertThat(RecordingPolicy.objectKey("audio/webm", id)).endsWith(".webm")
    }

    @Test
    fun `업로드는 면접 종료 24시간 뒤까지 받는다`() {
        val endsAt = Instant.parse("2027-01-02T11:50:00Z")
        val window = java.time.Duration.ofHours(24)
        assertThat(RecordingPolicy.isUploadOpen(endsAt, null, endsAt.plus(window), window)).isTrue()
        assertThat(RecordingPolicy.isUploadOpen(endsAt, null, endsAt.plus(window).plusSeconds(1), window)).isFalse()
        // 조기 종료하면 실제 종료 시각부터 센다
        val finished = endsAt.minusSeconds(600)
        assertThat(RecordingPolicy.isUploadOpen(endsAt, finished, finished.plus(window).plusSeconds(1), window)).isFalse()
        // 시작 전 자유방은 종료 시각이 없다
        assertThat(RecordingPolicy.isUploadOpen(null, null, endsAt, window)).isTrue()
    }
}
