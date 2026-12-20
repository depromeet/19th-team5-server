package com.depromeet.core.global.security

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher

/**
 * 세션 없이 `Authorization: Bearer` 액세스 토큰으로 인증한다 (RFC 6750).
 * 토큰 검증 규칙은 auth.jwt.JwtConfig에 있다.
 */
@Configuration
class SecurityConfig(
    private val problemHandler: ProblemSecurityHandler,
) {
    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        http {
            csrf { disable() }
            formLogin { disable() }
            httpBasic { disable() }
            logout { disable() }
            sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
            authorizeHttpRequests {
                authorize("/actuator/health", permitAll)
                authorize(JWKS_PATH, permitAll)
                TOKENLESS_PATHS.forEach { authorize(it, permitAll) }
                API_DOCS_PATHS.forEach { authorize(it, permitAll) }
                authorize("/api/v1/admin/**", hasRole("ADMIN"))
                authorize(anyRequest, authenticated)
            }
            oauth2ResourceServer {
                bearerTokenResolver = bearerTokenResolver()
                jwt { jwtAuthenticationConverter = rolesToAuthorities() }
                authenticationEntryPoint = problemHandler
                accessDeniedHandler = problemHandler
            }
            exceptionHandling {
                authenticationEntryPoint = problemHandler
                accessDeniedHandler = problemHandler
            }
        }
        return http.build()
    }

    /**
     * 액세스 토큰 없이 부르는 경로에서는 Authorization 헤더를 읽지 않는다.
     * 읽으면 만료 토큰이 붙어 온 로그인·재발급이 401 TOKEN_EXPIRED가 되고, 프론트는 재발급을 다시 부르며 맴돈다.
     */
    private fun bearerTokenResolver(): BearerTokenResolver {
        val default = DefaultBearerTokenResolver()
        val tokenless = TOKENLESS_PATHS.map { PathPatternRequestMatcher.pathPattern(it) }
        return BearerTokenResolver { request ->
            if (tokenless.any { it.matches(request) }) null else default.resolve(request)
        }
    }

    /** `roles: ["MEMBER"]` → `ROLE_MEMBER`. 회원 ID는 `sub`에서 꺼낸다. */
    private fun rolesToAuthorities(): JwtAuthenticationConverter =
        JwtAuthenticationConverter().apply {
            setJwtGrantedAuthoritiesConverter(
                JwtGrantedAuthoritiesConverter().apply {
                    setAuthoritiesClaimName("roles")
                    setAuthorityPrefix("ROLE_")
                },
            )
        }

    companion object {
        /** 공개키 목록. realtime이 받아 간다 */
        const val JWKS_PATH = "/.well-known/jwks.json"

        /** 액세스 토큰 없이 부르는 API. 재발급·로그아웃은 리프레시 쿠키만 본다. 처리방침 본문은 가입 화면에서 로그인 전에 읽는다. 공지 배너는 비회원도 본다(LOB-09) */
        val TOKENLESS_PATHS =
            listOf(
                "/api/v1/auth/email-verifications",
                "/api/v1/auth/email-verifications/confirm",
                "/api/v1/auth/signup",
                "/api/v1/auth/password-reset",
                "/api/v1/auth/login",
                "/api/v1/auth/reissue",
                "/api/v1/auth/logout",
                "/api/v1/terms/privacy",
                "/api/v1/notices/banner",
            )

        /** 액세스 토큰 없이 부르는 API 전체. API 문서에서 자물쇠와 401 응답을 빼는 데 쓴다 */
        val PUBLIC_API_PATHS = TOKENLESS_PATHS + JWKS_PATH

        /** API 문서(springdoc). 문서를 끈 프로필에서는 경로 자체가 없다 */
        val API_DOCS_PATHS = listOf("/v3/api-docs", "/v3/api-docs/**", "/v3/api-docs.yaml", "/swagger-ui.html", "/swagger-ui/**")
    }
}
