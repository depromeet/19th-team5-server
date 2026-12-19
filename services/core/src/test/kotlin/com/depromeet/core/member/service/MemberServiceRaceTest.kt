package com.depromeet.core.member.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.terms.TermAgreementRepository
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.security.crypto.factory.PasswordEncoderFactories
import java.time.Clock
import java.time.Instant
import java.util.Optional

/**
 * DB 잠금으로 순서를 만들 수 없는 경합. 조건부 UPDATE가 잠금을 기다리지 않고 0행으로 끝난 직후,
 * 다시 읽기 전에 다른 요청이 커밋한 경우를 저장소를 가짜로 바꿔 만든다.
 */
class MemberServiceRaceTest {
    private val repository: MemberRepository = mock(MemberRepository::class.java)
    private val service = MemberService(
            repository,
            mock(TermAgreementRepository::class.java),
            PasswordEncoderFactories.createDelegatingPasswordEncoder(),
            Clock.systemUTC(),
        )

    @Test
    fun `프로필 변경이 0행인 사이 온보딩이 커밋되면 500이 아니라 409 NOT_ONBOARDED`() {
        `when`(repository.changeProfile(anyLong(), any(), any(), any(Instant::class.java) ?: Instant.EPOCH)).thenReturn(0)
        `when`(repository.findById(1L)).thenReturn(Optional.of(onboardedMember()))

        assertThatThrownBy { service.changeProfile(1L, 2, null) }
            .isInstanceOf(BusinessException::class.java)
            .extracting("errorCode")
            .isEqualTo(ErrorCode.NOT_ONBOARDED)
    }

    private fun onboardedMember(): Member =
        Member("user@example.com", "{bcrypt}hash", Instant.EPOCH).also {
            Member::class.java
                .getDeclaredField("nickname")
                .apply { isAccessible = true }
                .set(it, "노을")
        }
}
