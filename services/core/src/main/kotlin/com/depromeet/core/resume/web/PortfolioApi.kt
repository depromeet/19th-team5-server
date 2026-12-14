package com.depromeet.core.resume.web

import com.depromeet.core.global.error.ErrorCode.INVALID_FILE_TYPE
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.error.ErrorCode.PORTFOLIO_LIMIT_REACHED
import com.depromeet.core.global.error.ErrorCode.PORTFOLIO_TOO_LARGE
import com.depromeet.core.global.error.ErrorCode.PORTFOLIO_UPLOAD_INCOMPLETE
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [PortfolioController]의 API 문서. 명세: 노션 멤버 API 명세, 설계: docs/design/resume.md 「포트폴리오」, ADR-0044 */
@Tag(
    name = "포트폴리오",
    description =
        "PDF를 S3에 두는 2단계 업로드. 시작(`POST`)이 업로드 URL을 주고, 브라우저가 그 URL로 파일을 직접 `PUT`한 뒤, " +
            "완료(`POST …/complete`)를 부르면 서버가 파일을 확인한다. 완료해야 서류로 센다. 내 것만 다루고 탈퇴한 회원의 토큰은 401 INVALID_TOKEN",
)
interface PortfolioApi {
    @Operation(summary = "포트폴리오 목록", description = "완료된 것만, 나중에 올린 것 먼저. 없으면 `items: []`")
    fun list(jwt: Jwt): PortfolioListResponse

    @Operation(
        summary = "업로드 시작",
        description =
            "- 파일 이름은 `.pdf`(대소문자 무시)로 끝나야 한다. 공백만 있거나 제어 문자가 있으면 400 INVALID_REQUEST\n" +
                "- `sizeBytes`는 1 이상이고 상한(기본 20MB) 이하\n" +
                "- 개수 상한(기본 2개)은 완료된 것과 업로드 중인 것을 함께 센다. 15분 안에 완료하지 않은 업로드는 세지 않는다\n" +
                "- 응답의 `upload`로 파일을 올린다. 선언한 크기와 `Content-Type`이 다르면 저장소가 403으로 거절한다",
    )
    @ApiResponse(responseCode = "201", description = "시작 성공. 업로드 URL을 돌려준다")
    @ApiErrorCodes(INVALID_REQUEST, INVALID_FILE_TYPE, PORTFOLIO_TOO_LARGE, PORTFOLIO_LIMIT_REACHED)
    fun start(
        jwt: Jwt,
        request: StartPortfolioRequest,
    ): PortfolioStartResponse

    @Operation(
        summary = "업로드 완료",
        description =
            "파일을 올린 뒤 부른다. 서버가 파일 크기와 앞 5바이트(`%PDF-`)를 확인한다.\n\n" +
                "- 아직 올라오지 않았으면 409 PORTFOLIO_UPLOAD_INCOMPLETE. 같은 URL로 다시 올리고 다시 부르면 된다\n" +
                "- 크기가 선언과 다르거나 PDF가 아니면 파일과 기록을 지우고 400 INVALID_FILE_TYPE\n" +
                "- 시작한 지 15분이 지나 만료된 업로드는 404 NOT_FOUND. 처음부터 다시 시작한다\n" +
                "- 이미 완료한 것을 다시 불러도 같은 200이다",
    )
    @ApiErrorCodes(INVALID_FILE_TYPE, NOT_FOUND, PORTFOLIO_UPLOAD_INCOMPLETE)
    fun complete(
        jwt: Jwt,
        portfolioId: Long,
    ): PortfolioResponse

    @Operation(summary = "파일 읽기 링크", description = "완료된 것만. 5분짜리 URL을 돌려준다. 업로드 중인 것과 남의 것은 404")
    @ApiErrorCodes(NOT_FOUND)
    fun file(
        jwt: Jwt,
        portfolioId: Long,
    ): PortfolioFileResponse

    @Operation(summary = "포트폴리오 삭제", description = "완료된 것과 업로드 중인 것 모두 지울 수 있다. 되돌릴 수 없다. 남의 것과 없는 것은 같은 404")
    @ApiResponse(responseCode = "204", description = "삭제 성공")
    @ApiErrorCodes(NOT_FOUND)
    fun delete(
        jwt: Jwt,
        portfolioId: Long,
    ): ResponseEntity<Void>
}
