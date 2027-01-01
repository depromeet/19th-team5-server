package com.depromeet.core.member.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.Avatar
import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.domain.NicknamePolicy
import com.depromeet.core.member.domain.PasswordPolicy
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.terms.TermAgreement
import com.depromeet.core.terms.TermAgreementRepository
import com.depromeet.core.terms.TermType
import org.hibernate.exception.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/** 로그인에서 비밀번호를 확인한 회원과, 그때 DB에 있던 해시 (ADR-0027) */
data class Authenticated(
    val member: Member,
    val verifiedHash: String,
)

/**
 * 회원가입과 이메일·비밀번호 확인.
 * 해싱은 일부러 느린 계산(BCrypt cost 10, 약 0.1초)이라 트랜잭션 밖에서 한다. DB 연결을 붙잡지 않게 하려고.
 */
@Service
class MemberService(
    private val memberRepository: MemberRepository,
    private val termAgreementRepository: TermAgreementRepository,
    private val passwordEncoder: PasswordEncoder,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 없는 이메일도 이 해시와 비교해 "있는 이메일"과 응답 시간을 맞춘다 */
    private val dummyHash: String = checkNotNull(passwordEncoder.encode(DUMMY_PASSWORD))

    /**
     * 가입. 비밀번호를 해싱한 뒤 [signupEncoded]로 저장한다. 처리방침 버전 확인은 부르는 쪽이 먼저 한다 (`PrivacyTerms.requireCurrent`).
     * 회원과 동의가 함께 커밋되도록 트랜잭션을 건다. 이 경로는 해싱이 트랜잭션 안에서 돈다. 운영의 가입은 해싱을 밖에서 끝내는 `AuthService.signup`을 쓴다.
     */
    @Transactional
    fun signup(
        email: String,
        rawPassword: String,
        privacyVersion: String,
    ): Member = signupEncoded(email, encodeNewPassword(rawPassword), privacyVersion)

    /**
     * 비밀번호를 이미 해싱한 가입. 이메일 인증 토큰 소비와 같은 트랜잭션에서 회원을 저장하려고 해싱과 저장을 나눴다.
     * 해싱은 트랜잭션 밖에서 끝낸다 ([encodeNewPassword]).
     * 회원과 개인정보 수집·이용 동의를 한 트랜잭션에 저장한다. 이메일이 겹쳐 롤백되면 동의 행도 남지 않는다.
     */
    @Transactional
    fun signupEncoded(
        email: String,
        hash: String,
        privacyVersion: String,
    ): Member {
        val now = clock.instant()
        val member =
            try {
                memberRepository.save(Member(Member.normalizeEmail(email), hash, now))
            } catch (e: DataIntegrityViolationException) {
                // 먼저 조회하지 않고 유니크 제약으로 막는다. 동시에 두 요청이 와도 하나만 들어간다
                if (violates(e, EMAIL_UNIQUE_CONSTRAINT)) throw BusinessException(ErrorCode.DUPLICATE_EMAIL)
                throw e
            }
        termAgreementRepository.save(TermAgreement(member.id!!, TermType.PRIVACY, privacyVersion, now))
        return member
    }

    /**
     * 이메일·비밀번호가 맞고 탈퇴하지 않은 회원과, 지금 DB에 있는 것으로 확인한 해시를 돌려준다.
     * 없는 이메일, 틀린 비밀번호, 탈퇴 회원은 모두 같은 INVALID_CREDENTIALS다. 어느 쪽인지 알려 주지 않는다.
     * 돌려준 해시는 토큰을 발급하기 전에 [lockForLogin]으로 다시 확인한다 (ADR-0027).
     */
    fun authenticate(
        email: String,
        rawPassword: String,
    ): Authenticated {
        val member = memberRepository.findByEmail(Member.normalizeEmail(email))
        val matches = passwordMatches(member?.passwordHash, rawPassword)

        if (member == null || !matches || member.status == MemberStatus.WITHDRAWN) {
            throw BusinessException(ErrorCode.INVALID_CREDENTIALS)
        }
        val hash = member.passwordHash!!
        val verifiedHash = if (passwordEncoder.upgradeEncoding(hash)) rehash(member.id!!, hash, rawPassword) else hash
        return Authenticated(member, verifiedHash)
    }

    /**
     * 알고리즘이나 cost가 바뀐 옛 해시는 원문을 아는 지금 다시 저장한다 (ADR-0012). DB에 남은 해시를 돌려준다.
     * 옮기기는 덤이다. 실패해도 로그인은 성공시키고 다음 로그인 때 다시 시도한다.
     * 그 사이 비밀번호가 바뀌어 0행이면 옛 해시를 돌려주고, [lockForLogin]이 바뀐 것을 보고 거절한다.
     */
    private fun rehash(
        id: Long,
        oldHash: String,
        rawPassword: String,
    ): String =
        runCatching {
            val newHash = checkNotNull(passwordEncoder.encode(rawPassword))
            if (memberRepository.updatePasswordHashIfUnchanged(id, oldHash, newHash, clock.instant()) == 1) newHash else oldHash
        }.getOrElse {
            log.warn("비밀번호 해시 다시 저장 실패: memberId={}", id, it)
            oldHash
        }

    /**
     * 로그인 토큰 발급 직전. 회원 행을 잠그고 [authenticate]가 확인한 해시가 그대로인지 다시 본다 (ADR-0027).
     * 그 사이 비밀번호가 바뀌었거나 탈퇴했으면 로그인 실패와 같은 401 INVALID_CREDENTIALS다. 호출하는 쪽의 트랜잭션 안에서 부른다.
     */
    fun lockForLogin(
        id: Long,
        verifiedHash: String,
    ) {
        val member = memberRepository.findByIdForUpdate(id)
        if (member == null || member.status == MemberStatus.WITHDRAWN || member.passwordHash != verifiedHash) {
            throw BusinessException(ErrorCode.INVALID_CREDENTIALS)
        }
    }

    /** 탈퇴하지 않은 회원. 재발급 때 토큰 주인이 아직 쓸 수 있는 계정인지 본다 */
    fun findActive(id: Long): Member? = memberRepository.findById(id).orElse(null)?.takeIf { it.status != MemberStatus.WITHDRAWN }

    /**
     * 회원 API용. 액세스 토큰은 탈퇴 뒤에도 만료까지 유효하므로(ADR-0005) 여기서 막는다.
     * 탈퇴 회원의 토큰은 「쓸 수 없는 토큰」이라 401 INVALID_TOKEN이다.
     */
    fun getActive(id: Long): Member = findActive(id) ?: throw BusinessException(ErrorCode.INVALID_TOKEN)

    fun onboard(
        id: Long,
        nickname: String,
        avatarId: Int,
        careerLevel: CareerLevel?,
    ): Member {
        if (!NicknamePolicy.isValid(nickname) || !Avatar.isValid(avatarId)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        getActive(id)
        val updated =
            try {
                memberRepository.onboard(id, nickname, avatarId.toShort(), careerLevel, clock.instant())
            } catch (e: DataIntegrityViolationException) {
                if (violates(e, NICKNAME_UNIQUE_CONSTRAINT)) throw BusinessException(ErrorCode.DUPLICATE_NICKNAME)
                throw e
            }
        if (updated == 0) {
            // 0행은 이미 온보딩했거나, 위 확인 뒤에 탈퇴가 커밋된 경우다. 다시 읽어 탈퇴면 401로 가린다
            getActive(id)
            throw BusinessException(ErrorCode.ALREADY_ONBOARDED)
        }
        return getActive(id)
    }

    /**
     * 아바타와 경력 구분 중 보낸 값만 바꾼다. null은 「바꾸지 않음」이다 (ADR-0034).
     * 0행이면 다시 읽어 탈퇴면 401, 아니면 온보딩 전이라 409다.
     */
    fun changeProfile(
        id: Long,
        avatarId: Int?,
        careerLevel: CareerLevel?,
    ): Member {
        if (avatarId == null && careerLevel == null) throw BusinessException(ErrorCode.INVALID_REQUEST)
        if (avatarId != null && !Avatar.isValid(avatarId)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        if (memberRepository.changeProfile(id, avatarId?.toShort(), careerLevel, clock.instant()) == 0) {
            getActive(id)
            throw BusinessException(ErrorCode.NOT_ONBOARDED)
        }
        return getActive(id)
    }

    /**
     * 비밀번호가 해시와 맞는지. 해시가 없으면(없는 회원, 탈퇴 회원) 더미 해시와 비교해 응답 시간을 맞춘다.
     * 72바이트를 넘는 입력은 BCrypt에 넣지 않는다. 대신 더미 값으로 같은 시간만큼 계산하고 false다.
     */
    fun passwordMatches(
        hash: String?,
        rawPassword: String,
    ): Boolean {
        val usable = PasswordPolicy.fitsHashInput(rawPassword)
        val matches = passwordEncoder.matches(if (usable) rawPassword else DUMMY_PASSWORD, hash ?: dummyHash)
        return matches && usable && hash != null
    }

    /** 새 비밀번호 규칙 확인과 해싱. 느린 계산이라 트랜잭션 밖에서 부른다 */
    fun encodeNewPassword(rawPassword: String): String {
        if (!PasswordPolicy.isValid(rawPassword)) throw BusinessException(ErrorCode.INVALID_PASSWORD_FORMAT)
        return checkNotNull(passwordEncoder.encode(rawPassword))
    }

    /**
     * 비밀번호 변경 트랜잭션 안에서 부른다. 회원 행을 잠그고, 확인에 쓴 해시가 아직 그대로인지 본다.
     * 확인과 이 사이에 다른 요청이 비밀번호를 바꾸거나 탈퇴했으면 진행하지 않는다.
     */
    fun lockVerified(
        id: Long,
        verifiedHash: String,
    ): Member {
        val member =
            memberRepository.findByIdForUpdate(id)?.takeIf { it.status != MemberStatus.WITHDRAWN }
                ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
        if (member.passwordHash != verifiedHash) throw BusinessException(ErrorCode.PASSWORD_MISMATCH)
        return member
    }

    /**
     * 이메일 인증을 마친 비밀번호 재설정. 호출하는 쪽 트랜잭션 안에서 부른다. 해시는 트랜잭션 밖에서 만들어 넘긴다.
     * 가입하지 않은 이메일이거나 탈퇴한 회원이면 아무것도 바꾸지 않고 null이다 (계정 존재 여부를 응답으로 드러내지 않는다, ADR-0057).
     */
    fun resetPassword(
        email: String,
        newHash: String,
    ): Long? {
        val member = memberRepository.findByEmailForUpdate(email)?.takeIf { it.status != MemberStatus.WITHDRAWN } ?: return null
        member.changePasswordHash(newHash, clock.instant())
        return member.id
    }

    /** 탈퇴 트랜잭션 안에서 회원 행을 잠근다. 이미 탈퇴한 회원의 토큰은 401로 거절한다. */
    fun lockForWithdrawal(id: Long): Member =
        memberRepository.findByIdForUpdate(id)?.takeIf { it.status != MemberStatus.WITHDRAWN }
            ?: throw BusinessException(ErrorCode.INVALID_TOKEN)

    /**
     * 서류를 쓰는 트랜잭션 안에서 맨 앞에 부른다. 회원 행을 FOR SHARE로 잠그고 탈퇴했는지 본다 (ADR-0035).
     * 탈퇴와 겹치면 어느 쪽이 먼저든 탈퇴한 회원의 서류가 남지 않는다.
     */
    fun lockForDocumentWrite(id: Long) {
        memberRepository.findByIdForShare(id)?.takeIf { it.status != MemberStatus.WITHDRAWN }
            ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
    }

    /** 운영자가 조회하는 회원. 없거나 탈퇴한 회원은 404다 */
    fun getForAdmin(id: Long): Member =
        memberRepository.findById(id).orElse(null)?.takeIf { it.status != MemberStatus.WITHDRAWN }
            ?: throw BusinessException(ErrorCode.NOT_FOUND)

    /** 운영자 작업의 대상 회원을 `FOR NO KEY UPDATE`로 잠그고 읽는다. 없거나 탈퇴한 회원은 404다. 호출하는 쪽의 트랜잭션 안에서 부른다 */
    fun lockForAdminAction(id: Long): Member =
        memberRepository.findByIdForReservation(id)?.takeIf { it.status != MemberStatus.WITHDRAWN }
            ?: throw BusinessException(ErrorCode.NOT_FOUND)

    /**
     * 개수를 세고 쓰는 서류 쓰기(포트폴리오 시작)가 맨 앞에 부른다. 회원 행을 FOR UPDATE로 잠그고 탈퇴했는지 본다.
     * FOR SHARE로는 동시에 시작한 두 요청이 같은 개수를 읽고 상한을 넘기므로, 같은 회원의 시작끼리 줄을 세운다 (ADR-0044).
     */
    fun lockForCountedDocumentWrite(id: Long) {
        memberRepository.findByIdForUpdate(id)?.takeIf { it.status != MemberStatus.WITHDRAWN }
            ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
    }

    private fun violates(
        e: Throwable,
        constraint: String,
    ): Boolean =
        generateSequence(e) { it.cause }
            .filterIsInstance<ConstraintViolationException>()
            .any { it.constraintName.equals(constraint, ignoreCase = true) }

    companion object {
        const val EMAIL_UNIQUE_CONSTRAINT = "uk_member_email"
        const val NICKNAME_UNIQUE_CONSTRAINT = "uk_member_nickname"
        private const val DUMMY_PASSWORD = "dummy-password-for-timing-1"
    }
}
