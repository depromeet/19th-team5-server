package com.depromeet.core.reservation.storage

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * 답변 녹음 업로드 설정. 설계: docs/design/answer-recording.md. 연결 설정은 포트폴리오와 함께 `portfolio.storage.*`를 쓴다.
 *
 * @property bucket 녹음 전용 버킷
 * @property maxFileBytes 질문 하나의 파일 최대 크기
 * @property pendingTtl 시작만 하고 완료하지 않은 업로드가 완료를 받지 않게 되기까지의 시간
 * @property uploadWindow 면접 종료 뒤 업로드를 시작할 수 있는 시간
 */
@ConfigurationProperties("recording")
data class RecordingProperties(
    val bucket: String = "recording",
    val maxFileBytes: Long = 30L * 1024 * 1024,
    val uploadUrlTtl: Duration = Duration.ofMinutes(5),
    val pendingTtl: Duration = Duration.ofMinutes(15),
    val uploadWindow: Duration = Duration.ofHours(24),
)
