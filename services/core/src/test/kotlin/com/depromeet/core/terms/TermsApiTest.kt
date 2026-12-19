package com.depromeet.core.terms

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.ErrorCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class TermsApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var privacyTerms: PrivacyTerms

    @Test
    fun `토큰 없이 처리방침의 현재 버전과 본문을 받는다`() {
        mockMvc.get("/api/v1/terms/privacy").andExpect {
            status { isOk() }
            jsonPath("$.version") { value("2026-12-19") }
            jsonPath("$.content") { value(containsString("개인정보")) }
        }
    }

    @Test
    fun `만료되거나 깨진 액세스 토큰이 붙어 있어도 401이 아니라 본문을 준다`() {
        mockMvc
            .get("/api/v1/terms/privacy") { header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt") }
            .andExpect { status { isOk() } }
    }

    @Test
    fun `지금 버전이 아니면 TERMS_VERSION_MISMATCH다`() {
        privacyTerms.requireCurrent(privacyTerms.version)

        assertThatThrownBy { privacyTerms.requireCurrent("2020-01-01") }
            .extracting("errorCode")
            .isEqualTo(ErrorCode.TERMS_VERSION_MISMATCH)
    }

    @Test
    fun `설정한 버전의 본문 파일이 없으면 시작하지 못한다`() {
        assertThatThrownBy { PrivacyTerms(TermsProperties("2000-01-01")) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("terms/privacy/2000-01-01.md")
    }

    @Test
    fun `버전이 날짜 형식이 아니면 시작하지 못한다`() {
        assertThatThrownBy { PrivacyTerms(TermsProperties("../application")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
