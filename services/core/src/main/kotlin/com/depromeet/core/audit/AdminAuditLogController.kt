package com.depromeet.core.audit

import com.depromeet.core.global.security.Permission
import com.depromeet.core.global.web.Page
import com.depromeet.core.member.web.AdminAccess
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/** 감사 로그 조회. 고치거나 지우는 API는 없다 (OPS-07) */
@RestController
@RequestMapping("/api/v1/admin/audit-logs")
class AdminAuditLogController(
    private val access: AdminAccess,
    private val service: AuditLogService,
) : AdminAuditLogApi {
    @GetMapping
    override fun search(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(required = false) from: LocalDate?,
        @RequestParam(required = false) to: LocalDate?,
        @RequestParam(required = false) adminId: Long?,
        @RequestParam(required = false) action: AuditAction?,
        @RequestParam(required = false) memberId: Long?,
        @RequestParam(required = false) pageToken: String?,
    ): Page<AuditLog> {
        access.check(jwt, Permission.AUDIT_LOG_READ)
        return service.search(AuditLogFilter(from, to, adminId, action, memberId), pageToken)
    }
}
