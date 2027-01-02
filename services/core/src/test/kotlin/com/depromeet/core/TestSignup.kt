package com.depromeet.core

import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

/** 테스트 프로필(local)은 인증코드를 고정값으로 만든다 (`auth.email.fixed-code`) */
const val TEST_EMAIL_CODE = "111111"

/** `terms.privacy.current`와 같아야 한다 */
const val TEST_PRIVACY_VERSION = "2027-01-02"

/**
 * 이메일 인증을 거쳐 검증 토큰을 받는다 (인증코드 발송 → 확인).
 * 테스트 프로필은 쿨타임 0, 일일 한도 1000이라 같은 이메일로 여러 번 불러도 막히지 않는다.
 */
fun MockMvc.verificationToken(
    email: String,
    purpose: String = "SIGNUP",
): String {
    post("/api/v1/auth/email-verifications") {
        contentType = MediaType.APPLICATION_JSON
        content = """{"email":"$email","purpose":"$purpose"}"""
    }.andExpect { status { isNoContent() } }
    val body =
        post("/api/v1/auth/email-verifications/confirm") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"email":"$email","purpose":"$purpose","code":"$TEST_EMAIL_CODE"}"""
        }.andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString
    return Regex("\"verificationToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
}

/** 가입 요청 본문. 이메일 인증을 먼저 거쳐 검증 토큰을 넣고, 개인정보 수집·이용에 동의한다 */
fun MockMvc.signupBody(
    email: String,
    password: String = "abcd1234!",
): String = """{"email":"$email","password":"$password","verificationToken":"${verificationToken(email)}","privacyConsent":{"agreed":true,"version":"$TEST_PRIVACY_VERSION"}}"""

/** 로그인 요청 본문. 가입된 이메일은 인증코드를 받을 수 없으므로 [signupBody]를 쓰지 않는다 */
fun loginBody(
    email: String,
    password: String = "abcd1234!",
): String = """{"email":"$email","password":"$password"}"""
