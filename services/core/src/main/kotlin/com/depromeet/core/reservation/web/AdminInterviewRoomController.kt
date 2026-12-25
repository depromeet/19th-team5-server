package com.depromeet.core.reservation.web

import com.depromeet.core.audit.ReasonRequest
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.AdminAccess
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.service.AdminInterviewRoomService
import com.depromeet.core.reservation.service.AdminRoomDetail
import com.depromeet.core.reservation.service.InterviewRoomService
import com.depromeet.core.reservation.service.NewRoom
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/** 운영자 면접방 조회·등록·취소·장애 보상. 설계: docs/design/admin.md */
@RestController
@RequestMapping("/api/v1/admin/interview-rooms")
class AdminInterviewRoomController(
    private val access: AdminAccess,
    private val service: InterviewRoomService,
    private val adminService: AdminInterviewRoomService,
) : AdminInterviewRoomApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(required = false) date: LocalDate?,
        @RequestParam(required = false) status: RoomStatus?,
    ): AdminInterviewRoomListResponse {
        access.check(jwt, Permission.ADMIN_ROOM_READ)
        return AdminInterviewRoomListResponse(adminService.list(date, status))
    }

    @GetMapping("/{roomId}")
    override fun detail(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
    ): AdminRoomDetail {
        access.check(jwt, Permission.ADMIN_ROOM_READ)
        return adminService.detail(roomId)
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: CreateInterviewRoomRequest,
    ): InterviewRoomResponse {
        val adminId = access.check(jwt, Permission.ROOM_CREATE)
        val room =
            NewRoom(
                title = request.title!!,
                roomType = request.roomType!!,
                startsAt = request.startsAt,
                opensAt = request.opensAt,
                intervieweeSeats = request.intervieweeSeats!!,
                interviewerSeats = request.interviewerSeats!!,
                roomRequestId = request.roomRequestId,
                scheduleType = request.scheduleType,
            )
        return InterviewRoomResponse.from(service.create(adminId, room))
    }

    @PostMapping("/{roomId}/start")
    override fun start(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
    ): ResponseEntity<Void> {
        service.start(access.check(jwt, Permission.ROOM_START), roomId)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{roomId}/cancel")
    override fun cancel(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
        @Valid @RequestBody request: ReasonRequest,
    ): ResponseEntity<Void> {
        service.cancel(access.check(jwt, Permission.ROOM_CANCEL), roomId, request.reason!!)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{roomId}/compensate")
    override fun compensate(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
        @Valid @RequestBody request: ReasonRequest,
    ): ResponseEntity<Void> {
        adminService.compensate(access.check(jwt, Permission.ROOM_COMPENSATE), roomId, request.reason!!)
        return ResponseEntity.noContent().build()
    }
}
