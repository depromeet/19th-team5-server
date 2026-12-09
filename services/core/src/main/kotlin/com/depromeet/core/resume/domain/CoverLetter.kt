package com.depromeet.core.resume.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/** 자기소개서 하나. 입력 규칙은 [CoverLetterPolicy]가 확인한 뒤에 만든다 (docs/design/resume.md) */
@Entity
@Table(name = "cover_letter")
class CoverLetter(
    memberId: Long,
    title: String,
    content: String,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    /** 주인. 바뀌지 않는다 */
    @Column(nullable = false, updatable = false)
    var memberId: Long = memberId
        protected set

    @Column(nullable = false)
    var title: String = title
        protected set

    @Column(nullable = false)
    var content: String = content
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column(nullable = false)
    var updatedAt: Instant = now
        protected set

    fun change(
        title: String?,
        content: String?,
        now: Instant,
    ) {
        title?.let { this.title = it }
        content?.let { this.content = it }
        updatedAt = now
    }
}
