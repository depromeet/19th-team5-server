package com.depromeet.core.resume.web

import com.depromeet.core.resume.domain.Portfolio
import com.depromeet.core.resume.service.PortfolioStart
import com.depromeet.core.resume.storage.PresignedDownload
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

/** 확장자·크기·파일 이름 규칙은 서비스에서 검사한다 */
data class StartPortfolioRequest(
    @field:NotNull
    @field:Schema(description = "화면에 보일 파일 이름. `.pdf`로 끝나야 한다", example = "내 포트폴리오.pdf")
    val fileName: String?,
    @field:NotNull
    @field:Schema(description = "파일 크기(바이트). 1 이상, 상한 이하. 업로드 URL이 이 크기로 서명된다", example = "1048576")
    val sizeBytes: Long?,
)

/** 완료된 포트폴리오. `uploadedAt`은 완료를 확인한 시각이다 */
data class PortfolioResponse(
    val id: Long,
    val fileName: String,
    val sizeBytes: Long,
    val uploadedAt: Instant,
) {
    companion object {
        fun from(portfolio: Portfolio): PortfolioResponse =
            PortfolioResponse(
                id = portfolio.id!!,
                fileName = portfolio.fileName,
                sizeBytes = portfolio.sizeBytes,
                uploadedAt = checkNotNull(portfolio.completedAt) { "완료되지 않은 포트폴리오" },
            )
    }
}

data class PortfolioListResponse(
    val items: List<PortfolioResponse>,
)

@Schema(description = "브라우저가 파일을 바로 올릴 요청. `headers`를 그대로 실어 `method`로 `url`에 보낸다")
data class UploadResponse(
    @field:Schema(description = "서명된 업로드 URL. 로그에 남기지 않는다")
    val url: String,
    @field:Schema(example = "PUT")
    val method: String,
    @field:Schema(description = "그대로 실어야 하는 헤더. `Content-Length`는 브라우저가 채운다", example = """{"Content-Type":"application/pdf"}""")
    val headers: Map<String, String>,
    @field:Schema(description = "이 시각 뒤에는 URL이 거절된다")
    val expiresAt: Instant,
)

data class PortfolioStartResponse(
    val id: Long,
    val fileName: String,
    val sizeBytes: Long,
    val upload: UploadResponse,
) {
    companion object {
        fun from(start: PortfolioStart): PortfolioStartResponse =
            PortfolioStartResponse(
                id = start.portfolio.id!!,
                fileName = start.portfolio.fileName,
                sizeBytes = start.portfolio.sizeBytes,
                upload =
                    UploadResponse(
                        url = start.upload.url,
                        method = start.upload.method,
                        headers = start.upload.headers,
                        expiresAt = start.upload.expiresAt,
                    ),
            )
    }
}

@Schema(description = "파일을 열 수 있는 URL. 5분만 유효하다. 로그에 남기지 않는다")
data class PortfolioFileResponse(
    val url: String,
    val expiresAt: Instant,
) {
    companion object {
        fun from(download: PresignedDownload): PortfolioFileResponse = PortfolioFileResponse(download.url, download.expiresAt)
    }
}
