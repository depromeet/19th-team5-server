package com.depromeet.core.member.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

@Entity
@Table(name = "member")
class Member(
    email: String,
    passwordHash: String,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    /** 탈퇴하면 NULL (ADR-0024) */
    @Column
    var email: String? = email
        protected set

    /** 탈퇴하면 NULL (ADR-0024) */
    @Column
    var passwordHash: String? = passwordHash
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var role: MemberRole = MemberRole.MEMBER
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: MemberStatus = MemberStatus.ACTIVE
        protected set

    /** 닉네임·아바타는 온보딩에서 한 번에 정한다. 경력 구분은 선택이라 온보딩 뒤에도 NULL일 수 있다. 온보딩 전과 탈퇴 뒤에는 모두 NULL (ADR-0022) */
    @Column
    var nickname: String? = null
        protected set

    @Column
    var avatarId: Short? = null
        protected set

    @Enumerated(EnumType.STRING)
    @Column
    var careerLevel: CareerLevel? = null
        protected set

    /** 노쇼 경고 횟수 (MEM-11). 제한이 풀린 뒤의 값은 [warningCountAt]으로 읽는다 */
    @Column(nullable = false)
    var warningCount: Int = 0
        protected set

    /** 노쇼 경고 2회로 제한된 경우 풀리는 시각 (MEM-11). 지난 값은 다음 경고까지 그대로 남는다 */
    @Column
    var restrictedUntil: Instant? = null
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column(nullable = false)
    var updatedAt: Instant = now
        protected set

    /** [now]의 상태. 노쇼 제한은 저장하지 않고 [restrictedUntil]로 계산한다 */
    fun statusAt(now: Instant): MemberStatus {
        val penalized = restrictedUntil?.let { it > now } == true
        return if (status == MemberStatus.ACTIVE && penalized) MemberStatus.RESTRICTED else status
    }

    /** [now]의 노쇼 경고 횟수. 제한이 풀리면 0부터 다시 센다 */
    fun warningCountAt(now: Instant): Int = if (restrictedUntil?.let { it <= now } == true) 0 else warningCount

    /** [now]에 이용 제한 중이면 풀리는 시각, 아니면 null */
    fun restrictedUntilAt(now: Instant): Instant? = restrictedUntil?.takeIf { it > now }

    /** 경고 1회 취소 (OPS-04). 1회 이하가 되면 이용 제한도 풀린다. 이미 0회면 바꾸지 않는다 */
    fun cancelWarning(now: Instant) {
        val left = warningCountAt(now) - 1
        if (left < 0) return
        warningCount = left
        if (left <= 1) restrictedUntil = null
        updatedAt = now
    }

    /** 이용 제한 해제 (OPS-05). 경고도 0회가 된다 */
    fun liftRestriction(now: Instant) {
        warningCount = 0
        restrictedUntil = null
        updatedAt = now
    }

    fun changePasswordHash(
        passwordHash: String,
        now: Instant,
    ) {
        this.passwordHash = passwordHash
        updatedAt = now
    }

    /** 행은 남기고 개인정보는 지운다 (ADR-0024). 남는 것은 id, role, status, warningCount, 시각뿐이다 */
    fun withdraw(now: Instant) {
        status = MemberStatus.WITHDRAWN
        email = null
        passwordHash = null
        nickname = null
        avatarId = null
        careerLevel = null
        updatedAt = now
    }

    companion object {
        const val WITHDRAWN_NICKNAME = "탈퇴한 사용자"

        /** 같은 주소를 대소문자만 바꿔 두 번 가입하지 못하게 소문자로 저장하고 찾는다 */
        fun normalizeEmail(email: String): String = email.lowercase()
    }
}
