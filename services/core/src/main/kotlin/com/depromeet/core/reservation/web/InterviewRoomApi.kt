package com.depromeet.core.reservation.web

import com.depromeet.core.audit.ReasonRequest
import com.depromeet.core.global.error.ErrorCode.ADMIN_ACTION_CONFLICT
import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.RESERVATION_LOCKED
import com.depromeet.core.global.error.ErrorCode.ROOM_REQUEST_ALREADY_OPENED
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.service.AdminRoomDetail
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt
import java.time.LocalDate

/** [InterviewRoomController]의 API 문서. 명세: 노션 면접방 API 명세, 설계: docs/design/reservation.md */
@Tag(name = "면접방", description = "로그인한 회원이면 누구나 본다(온보딩 전·이용 제한 회원 포함). 탈퇴한 회원의 토큰은 401 INVALID_TOKEN")
interface InterviewRoomApi {
    @Operation(
        summary = "역할·날짜별 면접방 목록",
        description =
            "공개된 방을 준다. 정원이 찬 방도 `seats.<역할>.remaining: 0`으로 나오고, 시작 1시간 전이 지난 방도 `status`와 함께 나온다. " +
                "예약할 수 있는 방은 `status: OPEN`이고 남은 자리가 있는 방이다. 공개 전·취소된 방은 나오지 않는다. " +
                "시작 시각 순, 같으면 id 순. 없으면 `items: []`. 오늘 목록은 끝나지 않은 자유방(`scheduleType: ON_DEMAND`)을 맨 앞에 준다",
    )
    @ApiErrorCodes(INVALID_REQUEST)
    fun list(
        jwt: Jwt,
        @Parameter(description = "`INTERVIEWEE` 또는 `INTERVIEWER`. 필수. 응답에는 두 역할의 자리가 다 있어서 서버는 거르는 데 쓰지 않는다", required = true) role:
            ReservationRole,
        @Parameter(description = "한국 날짜 `2026-12-03`. 없으면 오늘(한국 시각)", example = "2026-12-03") date: LocalDate?,
    ): InterviewRoomListResponse

    @Operation(
        summary = "면접방 상세",
        description = "취소된 방은 200, `status: CANCELED`. 시작 1시간 전이 지났거나 자리가 없는 방도 200이다. 없는 방과 공개 전 방은 같은 404",
    )
    @ApiErrorCodes(NOT_FOUND)
    fun detail(
        jwt: Jwt,
        roomId: Long,
    ): InterviewRoomResponse
}

/** [AdminInterviewRoomController]의 API 문서. `ADMIN` 역할이 아니면 403 */
@Tag(name = "운영자 · 면접방", description = "액세스 토큰의 `roles`에 `ADMIN`이 있어야 한다. 아니면 403 FORBIDDEN")
interface AdminInterviewRoomApi {
    @Operation(
        summary = "하루의 면접방 목록",
        description =
            "공개 전 방과 취소된 방도 준다. 시작 시각 순, 없으면 `items: []`. 조기 종료한 방은 실제 종료 시각부터 `FINISHED`다. " +
                "`reserved`는 본인이 취소한 예약과 탈퇴 회원을 뺀 예약 수이고, 방 취소로 취소된 예약은 센다. 자유방은 만든 날의 목록에 나오고, 끝나거나 취소되기 전에는 오늘 목록에도 나온다",
    )
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN)
    fun list(
        jwt: Jwt,
        @Parameter(description = "한국 날짜 `2026-12-03`. 없으면 오늘(한국 시각)", example = "2026-12-03") date: LocalDate?,
        @Parameter(description = "없으면 모든 상태") status: RoomStatus?,
    ): AdminInterviewRoomListResponse

    @Operation(
        summary = "면접방 상세와 참가자",
        description = "참가자는 예약마다 한 줄이고 본인이 취소한 예약도 준다. 탈퇴한 회원은 빠진다. `evaluation`은 평가표를 낼 수 있는 면접관에만 있다",
    )
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND)
    fun detail(
        jwt: Jwt,
        roomId: Long,
    ): AdminRoomDetail

    @Operation(
        summary = "면접방 등록",
        description =
            "응답은 상세와 같다. `Location` 헤더는 없다. `roomRequestId`를 보내면 그 개설 요청으로 만든 방이 되어 요청이 `OPENED`가 된다. " +
                "겹치는 시각의 방도 만들 수 있다. `scheduleType: ON_DEMAND`면 시각 없는 시연용 자유방을 만들고 바로 공개한다",
    )
    @ApiResponse(responseCode = "201", description = "등록 성공. 만든 방을 돌려준다")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, ROOM_REQUEST_ALREADY_OPENED)
    fun create(
        jwt: Jwt,
        request: CreateInterviewRoomRequest,
    ): InterviewRoomResponse

    @Operation(
        summary = "자유방 면접 시작",
        description =
            "대기실에 있는 참가자는 몇 초 안에 착석 단계로 넘어간다. 정규방, 취소된 방, 이미 시작한 방이거나 " +
                "면접자와 면접관이 1명 이상씩 예약하지 않았으면 409 `ADMIN_ACTION_CONFLICT`",
    )
    @ApiResponse(responseCode = "204", description = "시작 성공")
    @ApiErrorCodes(FORBIDDEN, NOT_FOUND, ADMIN_ACTION_CONFLICT)
    fun start(
        jwt: Jwt,
        roomId: Long,
    ): ResponseEntity<Void>

    @Operation(
        summary = "면접방 취소",
        description =
            "방은 지우지 않고 `CANCELED`로 바꾼다. 이미 취소된 방이면 409 `ADMIN_ACTION_CONFLICT`, " +
                "시작 시각 이후면 409 `RESERVATION_LOCKED`. 그 방의 `RESERVED` 예약은 `CANCELED`(`ROOM_CANCELED`)가 되고, 면접자의 면접권은 돌아온다. 이미 본인이 취소한 예약은 그대로(`MEMBER`)다. 자유방은 시작하기 전까지 취소할 수 있고 출석한 예약도 취소한다",
    )
    @ApiResponse(responseCode = "204", description = "취소 성공")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, RESERVATION_LOCKED, ADMIN_ACTION_CONFLICT)
    fun cancel(
        jwt: Jwt,
        roomId: Long,
        request: ReasonRequest,
    ): ResponseEntity<Void>

    @Operation(
        summary = "장애 보상",
        description =
            "본인이 취소한 예약과 탈퇴 회원을 빼고 참가자 전원이 노쇼인 방에 한 번만 한다. 아니면 409 `ADMIN_ACTION_CONFLICT`. " +
                "면접자에게 면접권 1장을 주고, 참가자 모두의 경고를 1회 취소한다 (OPS-02)",
    )
    @ApiResponse(responseCode = "204", description = "보상 성공")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, ADMIN_ACTION_CONFLICT)
    fun compensate(
        jwt: Jwt,
        roomId: Long,
        request: ReasonRequest,
    ): ResponseEntity<Void>
}
