package com.depromeet.core.member.web

import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.audit.ReasonRequest
import com.depromeet.core.global.security.Permission
import com.depromeet.core.global.web.Page
import com.depromeet.core.member.service.AdminMember
import com.depromeet.core.member.service.AdminMemberService
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.service.AdminReservation
import com.depromeet.core.reservation.service.AdminReservationService
import com.depromeet.core.reservation.service.AdminTicketTransaction
import com.depromeet.core.reservation.service.ReservationService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Clock

/** 운영자의 회원 조회와 면접권·경고·이용 제한 변경. 설계: docs/design/admin.md */
@RestController
@RequestMapping("/api/v1/admin/members")
class AdminMemberController(
    private val access: AdminAccess,
    private val adminMemberService: AdminMemberService,
    private val adminReservationService: AdminReservationService,
    private val memberService: MemberService,
    private val reservationService: ReservationService,
    private val auditLogService: AuditLogService,
    private val clock: Clock,
) : AdminMemberApi {
    @PostMapping("/search")
    override fun search(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestBody request: SearchMembersRequest,
    ): Page<AdminMember> {
        access.check(jwt, Permission.ADMIN_MEMBER_READ)
        return adminMemberService.search(request.query, request.status, request.pageToken)
    }

    @GetMapping("/{memberId}")
    override fun detail(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable memberId: Long,
    ): AdminMemberDetailResponse {
        access.check(jwt, Permission.ADMIN_MEMBER_READ)
        val member = memberService.getForAdmin(memberId)
        val now = clock.instant()
        return AdminMemberDetailResponse(
            member =
                AdminMember(
                    memberId = memberId,
                    nickname = member.nickname,
                    email = checkNotNull(member.email),
                    role = member.role,
                    status = member.statusAt(now),
                    createdAt = member.createdAt,
                ),
            warningCount = member.warningCountAt(now),
            restrictedUntil = member.restrictedUntilAt(now),
            ticketBalance = reservationService.ticketBalance(memberId),
            auditLogCount = auditLogService.countOf(memberId),
        )
    }

    @GetMapping("/{memberId}/reservations")
    override fun reservations(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable memberId: Long,
        @RequestParam(required = false) pageToken: String?,
    ): Page<AdminReservation> {
        access.check(jwt, Permission.ADMIN_MEMBER_READ)
        return adminReservationService.history(memberId, pageToken)
    }

    @GetMapping("/{memberId}/ticket-transactions")
    override fun ticketTransactions(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable memberId: Long,
        @RequestParam(required = false) pageToken: String?,
    ): Page<AdminTicketTransaction> {
        access.check(jwt, Permission.ADMIN_MEMBER_READ)
        return adminReservationService.ticketTransactions(memberId, pageToken)
    }

    @PostMapping("/{memberId}/adjust-tickets")
    override fun adjustTickets(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable memberId: Long,
        @Valid @RequestBody request: AdjustTicketsRequest,
    ): ResponseEntity<Void> {
        val adminId = access.check(jwt, Permission.TICKET_ADJUST)
        adminReservationService.adjustTickets(
            adminId,
            memberId,
            request.requestId!!,
            request.type!!,
            request.count!!,
            request.reason!!,
        )
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{memberId}/cancel-warning")
    override fun cancelWarning(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable memberId: Long,
        @Valid @RequestBody request: CancelWarningRequest,
    ): ResponseEntity<Void> {
        adminMemberService.cancelWarning(access.check(jwt, Permission.WARNING_CANCEL), memberId, request.requestId!!, request.reason!!)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{memberId}/lift-restriction")
    override fun liftRestriction(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable memberId: Long,
        @Valid @RequestBody request: ReasonRequest,
    ): ResponseEntity<Void> {
        adminMemberService.liftRestriction(access.check(jwt, Permission.RESTRICTION_LIFT), memberId, request.reason!!)
        return ResponseEntity.noContent().build()
    }
}
