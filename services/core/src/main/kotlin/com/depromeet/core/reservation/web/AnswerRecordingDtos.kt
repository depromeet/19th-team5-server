package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.AnswerRecording
import com.depromeet.core.reservation.service.RecordingStart
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

data class StartRecordingRequest(
    @field:NotNull
    @field:Schema(description = "`audio/webm` 또는 `audio/mp4`. `;codecs=…`는 떼고 본다", example = "audio/webm;codecs=opus")
    val contentType: String?,
    @field:NotNull
    @field:Schema(description = "파일 크기(바이트). 1 이상 30MB 이하", example = "1048576")
    val sizeBytes: Long?,
    @field:NotNull
    @field:Schema(description = "녹음 길이(초, 올림). 1~1800", example = "95")
    val durationSeconds: Int?,
)

@Schema(description = "브라우저가 녹음을 바로 올릴 요청. `headers`를 그대로 실어 `method`로 `url`에 보낸다")
data class RecordingUploadResponse(
    @field:Schema(description = "서명된 업로드 URL. 로그에 남기지 않는다")
    val url: String,
    @field:Schema(example = "PUT")
    val method: String,
    val headers: Map<String, String>,
    val expiresAt: Instant,
)

data class RecordingStartResponse(
    val questionId: String,
    val upload: RecordingUploadResponse,
) {
    companion object {
        fun from(start: RecordingStart): RecordingStartResponse =
            RecordingStartResponse(
                questionId = start.recording.askedQuestionId.toString(),
                upload = RecordingUploadResponse(start.upload.url, start.upload.method, start.upload.headers, start.upload.expiresAt),
            )
    }
}

data class RecordingResponse(
    val questionId: String,
    val durationSeconds: Int,
    val uploadedAt: Instant,
) {
    companion object {
        fun from(recording: AnswerRecording): RecordingResponse =
            RecordingResponse(
                questionId = recording.askedQuestionId.toString(),
                durationSeconds = recording.durationSeconds,
                uploadedAt = checkNotNull(recording.completedAt) { "완료되지 않은 녹음" },
            )
    }
}
