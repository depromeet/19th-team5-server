package com.depromeet.core.resume.web

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.MemberController.Companion.MERGE_PATCH_JSON
import com.depromeet.core.member.web.memberId
import com.depromeet.core.resume.domain.ExperienceContent
import com.depromeet.core.resume.domain.ExperiencePolicy
import com.depromeet.core.resume.service.Change
import com.depromeet.core.resume.service.ExperiencePatch
import com.depromeet.core.resume.service.ExperienceService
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
import java.time.YearMonth

/** 내 경험·경력. URL에 회원 ID를 받지 않고 토큰의 `sub`만 쓴다. 설계: docs/design/resume.md */
@RestController
@RequestMapping("/api/v1/members/me/experiences")
class ExperienceController(
    private val experienceService: ExperienceService,
    private val authorizationService: AuthorizationService,
) : ExperienceApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
    ): ExperienceListResponse {
        val memberId = jwt.memberId()
        authorizationService.check(
            Permission.RESUME_READ,
            AuthorizationContext(subjectId = memberId, resource = AuthorizationResource.Resume(ownerId = memberId)),
        )
        return ExperienceListResponse(experienceService.list(memberId).map(ExperienceResponse::from))
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: CreateExperienceRequest,
    ): ExperienceResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, ownContext(memberId))
        val content =
            ExperienceContent(
                title = request.title!!,
                role = request.role!!,
                description = request.description!!,
                startMonth = monthOf(request.startMonth!!),
                endMonth = request.endMonth?.let(::monthOf),
            )
        return ExperienceResponse.from(experienceService.create(memberId, content))
    }

    /**
     * 보낸 필드만 바꾼다. DTO로 받으면 모르는 필드가 무시되고 「안 보냄」과 `"endMonth": null`을 구분할 수 없어서 키를 직접 본다.
     * `endMonth`만 null을 받는다(재직 중으로 바꿈). 나머지 필드의 null, 문자열이 아닌 값, 모르는 키, 빈 본문은 400
     */
    @PatchMapping("/{experienceId}", consumes = [MERGE_PATCH_JSON, MediaType.APPLICATION_JSON_VALUE])
    override fun change(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable experienceId: Long,
        @RequestBody body: Map<String, Any?>,
    ): ExperienceResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, ownContext(memberId))
        if (!KEYS.containsAll(body.keys)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        val patch =
            ExperiencePatch(
                title = body.textOrNull(TITLE),
                role = body.textOrNull(ROLE),
                description = body.textOrNull(DESCRIPTION),
                startMonth = body.textOrNull(START_MONTH)?.let(::monthOf),
                endMonth = if (END_MONTH in body) Change((body[END_MONTH]?.let { it as? String ?: invalid() })?.let(::monthOf)) else null,
            )
        return ExperienceResponse.from(experienceService.update(memberId, experienceId, patch))
    }

    @DeleteMapping("/{experienceId}")
    override fun delete(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable experienceId: Long,
    ): ResponseEntity<Void> {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, ownContext(memberId))
        experienceService.delete(memberId, experienceId)
        return ResponseEntity.noContent().build()
    }

    private fun ownContext(memberId: Long) = AuthorizationContext(subjectId = memberId, resource = AuthorizationResource.Owned(memberId))

    private companion object {
        const val TITLE = "title"
        const val ROLE = "role"
        const val DESCRIPTION = "description"
        const val START_MONTH = "startMonth"
        const val END_MONTH = "endMonth"
        val KEYS = setOf(TITLE, ROLE, DESCRIPTION, START_MONTH, END_MONTH)

        fun invalid(): Nothing = throw BusinessException(ErrorCode.INVALID_REQUEST)

        fun monthOf(raw: String): YearMonth = ExperiencePolicy.parseMonth(raw) ?: invalid()

        /** 키가 없으면 null(바꾸지 않음). 키가 있으면 문자열이어야 한다 */
        fun Map<String, Any?>.textOrNull(key: String): String? = if (key in this) this[key] as? String ?: invalid() else null
    }
}
