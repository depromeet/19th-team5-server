package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.ErrorCode.INVALID_RECORDING_TYPE
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.RECORDING_ALREADY_UPLOADED
import com.depromeet.core.global.error.ErrorCode.RECORDING_TOO_LARGE
import com.depromeet.core.global.error.ErrorCode.RECORDING_UPLOAD_CLOSED
import com.depromeet.core.global.error.ErrorCode.RECORDING_UPLOAD_INCOMPLETE
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [AnswerRecordingController]의 API 문서. 설계: docs/design/answer-recording.md */
@Tag(name = "답변 녹음", description = "면접자가 질문별 답변 녹음을 S3에 올린다. 시작 → 브라우저 `PUT` → 완료")
interface AnswerRecordingApi {
    @Operation(
        summary = "녹음 업로드 시작",
        description = "내 면접자 예약이 받은 질문만. 완료 전에 다시 부르면 앞의 업로드를 버린다. 면접 종료 24시간 뒤까지",
    )
    @ApiResponse(responseCode = "201", description = "시작 성공. 업로드 URL을 돌려준다")
    @ApiErrorCodes(
        INVALID_REQUEST,
        INVALID_RECORDING_TYPE,
        RECORDING_TOO_LARGE,
        NOT_FOUND,
        RECORDING_ALREADY_UPLOADED,
        RECORDING_UPLOAD_CLOSED,
    )
    fun start(
        jwt: Jwt,
        reservationId: Long,
        questionId: Long,
        request: StartRecordingRequest,
    ): RecordingStartResponse

    @Operation(summary = "녹음 업로드 완료", description = "파일 크기와 컨테이너 형식을 확인한다. 이미 완료한 것을 다시 불러도 같은 200")
    @ApiErrorCodes(INVALID_RECORDING_TYPE, NOT_FOUND, RECORDING_UPLOAD_INCOMPLETE)
    fun complete(
        jwt: Jwt,
        reservationId: Long,
        questionId: Long,
    ): RecordingResponse
}
