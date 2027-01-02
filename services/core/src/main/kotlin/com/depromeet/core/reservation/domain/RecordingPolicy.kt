package com.depromeet.core.reservation.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 답변 녹음 입력 규칙 (docs/design/answer-recording.md, ADR-0071) */
object RecordingPolicy {
    private const val WEBM = "audio/webm"
    private const val MP4 = "audio/mp4"

    /** 면접 길이(30분)를 넘는 답변은 없다 */
    private const val DURATION_MAX_SECONDS = 1800

    private val EBML = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
    private val FTYP = "ftyp".toByteArray(Charsets.US_ASCII)

    /** `audio/webm;codecs=opus`처럼 붙은 값을 떼고 받는 형식만 돌려준다 */
    fun contentTypeOf(raw: String): String? =
        raw
            .substringBefore(';')
            .trim()
            .lowercase()
            .takeIf { it == WEBM || it == MP4 }

    /** 컨테이너 머리만 본다. webm은 EBML 머리, mp4는 4바이트 뒤의 `ftyp` */
    fun matchesFormat(
        contentType: String,
        head: ByteArray,
    ): Boolean =
        when (contentType) {
            WEBM -> head.size >= EBML.size && head.copyOf(EBML.size).contentEquals(EBML)
            MP4 -> head.size >= 8 && head.copyOfRange(4, 8).contentEquals(FTYP)
            else -> false
        }

    fun isValidDuration(seconds: Int): Boolean = seconds in 1..DURATION_MAX_SECONDS

    /** [endsAt]은 예정 종료 시각. 조기 종료하면 실제 종료부터 센다. 시작 전 자유방은 종료 시각이 없어 열려 있다 */
    fun isUploadOpen(
        endsAt: Instant?,
        finishedAt: Instant?,
        now: Instant,
        window: Duration,
    ): Boolean = endsAt == null || !now.isAfter(EvaluationPolicy.finishedAt(endsAt, finishedAt).plus(window))

    fun objectKey(
        contentType: String,
        id: UUID = UUID.randomUUID(),
    ): String = "$FINAL_PREFIX/$id.${if (contentType == MP4) "mp4" else "webm"}"

    /** 브라우저가 올리는 키. 완료 때 검증한 객체만 [objectKey]로 복사한다 (ADR-0044와 같다) */
    fun uploadKey(objectKey: String): String {
        require(objectKey.startsWith("$FINAL_PREFIX/")) { "완료 키가 아니다" }
        return UPLOAD_PREFIX + objectKey.removePrefix(FINAL_PREFIX)
    }

    private const val FINAL_PREFIX = "recordings"
    private const val UPLOAD_PREFIX = "recording-uploads"
}
