package com.depromeet.core.resume.domain

import jakarta.persistence.AttributeConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Converter
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

/** 경험·경력 하나. 입력 규칙은 [ExperiencePolicy]가 확인한 뒤에 만든다 (docs/design/resume.md) */
@Entity
@Table(name = "experience")
class Experience(
    memberId: Long,
    content: ExperienceContent,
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
    var title: String = content.title
        protected set

    @Column(nullable = false)
    var role: String = content.role
        protected set

    @Column(nullable = false)
    var description: String = content.description
        protected set

    /** DB에는 그 달 1일로 저장한다 */
    @Convert(converter = YearMonthConverter::class)
    @Column(nullable = false)
    var startMonth: YearMonth = content.startMonth
        protected set

    /** null이면 재직 중 */
    @Convert(converter = YearMonthConverter::class)
    @Column
    var endMonth: YearMonth? = content.endMonth
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column(nullable = false)
    var updatedAt: Instant = now
        protected set

    val content: ExperienceContent
        get() = ExperienceContent(title, role, description, startMonth, endMonth)

    fun change(
        content: ExperienceContent,
        now: Instant,
    ) {
        title = content.title
        role = content.role
        description = content.description
        startMonth = content.startMonth
        endMonth = content.endMonth
        updatedAt = now
    }
}

/** 경험 하나의 내용. 등록 요청과 수정 뒤의 값을 같은 규칙으로 검사하려고 한데 묶는다 */
data class ExperienceContent(
    val title: String,
    val role: String,
    val description: String,
    val startMonth: YearMonth,
    val endMonth: YearMonth?,
)

@Converter
class YearMonthConverter : AttributeConverter<YearMonth?, LocalDate?> {
    override fun convertToDatabaseColumn(attribute: YearMonth?): LocalDate? = attribute?.atDay(1)

    override fun convertToEntityAttribute(dbData: LocalDate?): YearMonth? = dbData?.let(YearMonth::from)
}
