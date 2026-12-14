package com.depromeet.core.resume.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Duration
import java.time.Instant

/**
 * 포트폴리오 PDF 하나의 메타데이터. 파일은 S3에 있다. 입력 규칙은 [PortfolioPolicy]가 확인한 뒤에 만든다.
 * 시작하면 [PortfolioStatus.PENDING]이고, 완료 요청에서 S3 객체를 확인하면 [PortfolioStatus.COMPLETE]가 된다 (ADR-0044).
 */
@Entity
@Table(name = "portfolio")
class Portfolio(
    memberId: Long,
    fileName: String,
    sizeBytes: Long,
    objectKey: String,
    now: Instant,
    pendingTtl: Duration,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    /** 주인. 바뀌지 않는다 */
    @Column(nullable = false, updatable = false)
    var memberId: Long = memberId
        protected set

    @Column(nullable = false, updatable = false)
    var fileName: String = fileName
        protected set

    /** 시작 때 선언한 크기. 완료 때 S3 객체의 실제 크기와 같아야 한다 */
    @Column(nullable = false, updatable = false)
    var sizeBytes: Long = sizeBytes
        protected set

    @Column(nullable = false, updatable = false, unique = true)
    var objectKey: String = objectKey
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: PortfolioStatus = PortfolioStatus.PENDING
        protected set

    /** `PENDING`이 정리 대상이 되는 시각 */
    @Column(nullable = false, updatable = false)
    var expiresAt: Instant = now.plus(pendingTtl)
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    /** `COMPLETE`일 때만 값이 있다. API의 `uploadedAt` */
    @Column
    var completedAt: Instant? = null
        protected set

    val isComplete: Boolean get() = status == PortfolioStatus.COMPLETE

    /** 만료된 `PENDING`만 정리 대상이다. `COMPLETE`는 만료되지 않는다 */
    fun isExpiredPending(now: Instant): Boolean = status == PortfolioStatus.PENDING && !expiresAt.isAfter(now)

    /** 완료한다. 이미 `COMPLETE`면 처음 시각을 그대로 둔다(완료 요청을 다시 보내도 같은 결과) */
    fun complete(now: Instant) {
        if (isComplete) return
        status = PortfolioStatus.COMPLETE
        completedAt = now
    }
}
