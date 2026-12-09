package com.depromeet.core.resume.web

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.MemberController.Companion.MERGE_PATCH_JSON
import com.depromeet.core.member.web.memberId
import com.depromeet.core.resume.service.CoverLetterService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** 내 자기소개서. URL에 회원 ID를 받지 않고 토큰의 `sub`만 쓴다. 설계: docs/design/resume.md */
@RestController
@RequestMapping("/api/v1/members/me/cover-letters")
class CoverLetterController(
    private val coverLetterService: CoverLetterService,
    private val authorizationService: AuthorizationService,
) : CoverLetterApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
    ): CoverLetterListResponse {
        val memberId = jwt.memberId()
        authorizationService.check(
            Permission.RESUME_READ,
            AuthorizationContext(subjectId = memberId, resource = AuthorizationResource.Resume(ownerId = memberId)),
        )
        return CoverLetterListResponse(coverLetterService.list(memberId).map(CoverLetterResponse::from))
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: CreateCoverLetterRequest,
    ): CoverLetterResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, ownContext(memberId))
        return CoverLetterResponse.from(coverLetterService.create(memberId, request.title!!, request.content!!))
    }

    /** 보낸 필드만 바꾼다. 모르는 키, null, 문자열이 아닌 값, 빈 본문은 400 */
    @PatchMapping("/{coverLetterId}", consumes = [MERGE_PATCH_JSON, MediaType.APPLICATION_JSON_VALUE])
    override fun change(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable coverLetterId: Long,
        @RequestBody body: Map<String, Any?>,
    ): CoverLetterResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, ownContext(memberId))
        if (!KEYS.containsAll(body.keys)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        return CoverLetterResponse.from(
            coverLetterService.update(memberId, coverLetterId, body.textOrNull(TITLE), body.textOrNull(CONTENT)),
        )
    }

    @DeleteMapping("/{coverLetterId}")
    override fun delete(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable coverLetterId: Long,
    ): ResponseEntity<Void> {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, ownContext(memberId))
        coverLetterService.delete(memberId, coverLetterId)
        return ResponseEntity.noContent().build()
    }

    private fun ownContext(memberId: Long) = AuthorizationContext(subjectId = memberId, resource = AuthorizationResource.Owned(memberId))

    private companion object {
        const val TITLE = "title"
        const val CONTENT = "content"
        val KEYS = setOf(TITLE, CONTENT)

        /** 키가 없으면 null(바꾸지 않음). 키가 있으면 문자열이어야 한다 */
        fun Map<String, Any?>.textOrNull(key: String): String? =
            if (key in this) this[key] as? String ?: throw BusinessException(ErrorCode.INVALID_REQUEST) else null
    }
}
