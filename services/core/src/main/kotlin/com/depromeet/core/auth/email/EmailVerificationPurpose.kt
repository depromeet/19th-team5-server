package com.depromeet.core.auth.email

/** 인증코드를 받는 목적. 같은 이메일이라도 용도가 다르면 코드, 쿨타임, 일일 한도를 따로 센다 */
enum class EmailVerificationPurpose {
    SIGNUP,
    PASSWORD_RESET,
}
