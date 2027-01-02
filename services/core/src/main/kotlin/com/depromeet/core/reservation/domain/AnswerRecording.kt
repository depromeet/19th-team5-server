package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Duration
import java.time.Instant

enum class RecordingStatus {
    PENDING,
    COMPLETE,
}

/** 질문 하나의 답변 녹음 메타데이터. 파일은 S3에 있다 (ADR-0071). 질문당 한 행이라 질문 ID가 PK다 */
@Entity
@Table(name = "answer_recording")
class AnswerRecording(
    askedQuestionId: Long,
    objectKey: String,
    contentType: String,
    sizeBytes: Long,
    durationSeconds: Int,
    now: Instant,
    pendingTtl: Duration,
) {
    @Id
    @Column(nullable = false, updatable = false)
    var askedQuestionId: Long = askedQuestionId
        protected set

    @Column(nullable = false, updatable = false, unique = true)
    var objectKey: String = objectKey
        protected set

    @Column(nullable = false, updatable = false)
    var contentType: String = contentType
        protected set

    @Column(nullable = false, updatable = false)
    var sizeBytes: Long = sizeBytes
        protected set

    /** 브라우저가 알려 준 길이. 서버는 오디오를 해석하지 않는다 */
    @Column(nullable = false, updatable = false)
    var durationSeconds: Int = durationSeconds
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: RecordingStatus = RecordingStatus.PENDING
        protected set

    @Column(nullable = false, updatable = false)
    var expiresAt: Instant = now.plus(pendingTtl)
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column
    var completedAt: Instant? = null
        protected set

    val isComplete: Boolean get() = status == RecordingStatus.COMPLETE

    fun isExpiredPending(now: Instant): Boolean = status == RecordingStatus.PENDING && !expiresAt.isAfter(now)
}
