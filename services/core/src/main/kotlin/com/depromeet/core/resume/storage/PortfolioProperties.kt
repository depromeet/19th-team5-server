package com.depromeet.core.resume.storage

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * 포트폴리오 업로드 정책 값. 정책(ONB-15, DAT-02)이 바뀌면 코드가 아니라 설정을 고친다. 설계: docs/design/resume.md 「포트폴리오」
 *
 * @property maxFileBytes 파일당 최대 크기
 * @property maxCount 회원당 최대 개수. 업로드 중인 것(PENDING)도 센다
 * @property uploadUrlTtl 업로드 URL 유효 시간
 * @property downloadUrlTtl 읽기 URL 유효 시간
 * @property pendingTtl 시작만 하고 완료하지 않은 PENDING이 정리 대상이 되기까지의 시간 (개발 임시값)
 */
@ConfigurationProperties("portfolio")
data class PortfolioProperties(
    val maxFileBytes: Long = 20L * 1024 * 1024,
    val maxCount: Int = 2,
    val uploadUrlTtl: Duration = Duration.ofMinutes(5),
    val downloadUrlTtl: Duration = Duration.ofMinutes(5),
    val pendingTtl: Duration = Duration.ofMinutes(15),
)
