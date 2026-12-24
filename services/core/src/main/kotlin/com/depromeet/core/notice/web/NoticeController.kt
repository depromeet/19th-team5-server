package com.depromeet.core.notice.web

import com.depromeet.core.audit.ReasonRequest
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.AdminAccess
import com.depromeet.core.member.web.MemberController.Companion.MERGE_PATCH_JSON
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.notice.service.NoticeService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** 로비 공지 조회. 설계: docs/design/lobby.md 「공지」 */
@RestController
@RequestMapping("/api/v1/notices")
class NoticeController(
    private val authorizationService: AuthorizationService,
    private val noticeService: NoticeService,
) : NoticeApi {
    /** PUBLIC. 토큰 없이 부르고 토큰이 붙어 와도 읽지 않는다 (SecurityConfig.TOKENLESS_PATHS) */
    @GetMapping("/banner")
    override fun banner(): NoticeBannerResponse = NoticeBannerResponse(noticeService.banner()?.let(NoticeResponse::from))

    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
    ): NoticeListResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.NOTICE_LIST, AuthorizationContext(memberId, jwt.memberRoles()))
        return NoticeListResponse(noticeService.list(memberId).map(NoticeResponse::from))
    }
}

/** 운영자 공지 관리 */
@RestController
@RequestMapping("/api/v1/admin/notices")
class AdminNoticeController(
    private val access: AdminAccess,
    private val noticeService: NoticeService,
) : AdminNoticeApi {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: CreateNoticeRequest,
    ): NoticeResponse {
        val adminId = access.check(jwt, Permission.NOTICE_WRITE)
        return NoticeResponse.from(noticeService.create(adminId, request.title!!, request.content!!, request.pinned ?: false))
    }

    /** `title`, `content`, `pinned`만 받는다. 모르는 키, null, 타입이 틀린 값은 400 */
    @PatchMapping("/{noticeId}", consumes = [MERGE_PATCH_JSON, MediaType.APPLICATION_JSON_VALUE])
    override fun change(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable noticeId: Long,
        @RequestBody body: Map<String, Any?>,
    ): NoticeResponse {
        val adminId = access.check(jwt, Permission.NOTICE_WRITE)
        if (!KEYS.containsAll(body.keys)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        return NoticeResponse.from(
            noticeService.change(
                adminId = adminId,
                noticeId = noticeId,
                title = body.valueOrNull<String>(TITLE),
                content = body.valueOrNull<String>(CONTENT),
                pinned = body.valueOrNull<Boolean>(PINNED),
            ),
        )
    }

    @PostMapping("/{noticeId}/delete")
    override fun delete(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable noticeId: Long,
        @Valid @RequestBody request: ReasonRequest,
    ): ResponseEntity<Void> {
        val adminId = access.check(jwt, Permission.NOTICE_WRITE)
        noticeService.delete(adminId, noticeId, request.reason!!)
        return ResponseEntity.noContent().build()
    }

    private companion object {
        const val TITLE = "title"
        const val CONTENT = "content"
        const val PINNED = "pinned"
        val KEYS = setOf(TITLE, CONTENT, PINNED)

        /** 키가 없으면 null(바꾸지 않음). 키가 있으면 [T] 타입이어야 한다(null 포함 그 밖의 값은 400) */
        inline fun <reified T> Map<String, Any?>.valueOrNull(key: String): T? =
            if (key in this) this[key] as? T ?: throw BusinessException(ErrorCode.INVALID_REQUEST) else null
    }
}
