package com.depromeet.core.global.config

import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.global.openapi.ErrorResponses
import com.depromeet.core.global.security.SecurityConfig
import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.security.SecurityRequirement
import io.swagger.v3.oas.models.security.SecurityScheme
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springdoc.core.customizers.OperationCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.AnnotatedElementUtils

/**
 * Swagger UI(`/swagger-ui.html`)에 보일 API 문서의 공통 정보.
 * 노출 여부는 application.yml의 `springdoc.*.enabled`로 정한다 (local 프로필에서만 켠다).
 * API별 설명은 컨트롤러가 구현하는 `*Api` 인터페이스에 둔다.
 */
@Configuration
class OpenApiConfig {
    @Bean
    fun openApi(): OpenAPI =
        OpenAPI()
            .info(Info().title("core API").version("v1"))
            .components(
                Components()
                    .addSecuritySchemes(BEARER, bearerScheme())
                    .addSchemas(ErrorResponses.SCHEMA_NAME, ErrorResponses.schema()),
            )
            // 모든 API에 기본으로 걸고, 토큰 없이 부르는 API는 publicApis()에서 뺀다
            .addSecurityItem(SecurityRequirement().addList(BEARER))

    /** 인터페이스 메서드의 @ApiErrorCodes를 상태별 에러 응답으로 바꾼다 */
    @Bean
    fun errorCodes(): OperationCustomizer =
        OperationCustomizer { operation, handlerMethod ->
            AnnotatedElementUtils
                .findMergedAnnotation(handlerMethod.method, ApiErrorCodes::class.java)
                ?.let { ErrorResponses.addTo(operation, it.value.toList()) }
            operation
        }

    /**
     * SecurityConfig의 공개 경로는 자물쇠를 빼고, 나머지에는 토큰 에러를 붙인다.
     * 공개 여부를 문서에 따로 적지 않아서 SecurityConfig와 어긋나지 않는다.
     */
    @Bean
    fun publicApis(): OpenApiCustomizer =
        OpenApiCustomizer { openApi ->
            openApi.paths.orEmpty().forEach { (path, item) ->
                item.readOperations().forEach { operation ->
                    if (path in SecurityConfig.PUBLIC_API_PATHS) {
                        operation.security = emptyList()
                    } else {
                        ErrorResponses.addTo(operation, listOf(ErrorCode.TOKEN_EXPIRED, ErrorCode.INVALID_TOKEN))
                    }
                }
            }
        }

    /**
     * 요청 DTO는 검증 전에 빠진 값을 받으려고 Kotlin에서 `String?`처럼 nullable로 둔다.
     * 하지만 null을 받는 API는 없으므로(필수 값은 검증에서, PATCH의 null은 컨트롤러에서 400) 문서에서는 null을 뺀다.
     */
    @Bean
    fun requestsAreNotNull(): OpenApiCustomizer =
        OpenApiCustomizer { openApi ->
            openApi.components.schemas
                .filterKeys { it.endsWith("Request") }
                .values
                .flatMap { it.properties.orEmpty().values }
                .forEach { property -> property.types = property.types?.minus("null") }
        }

    /** 액세스 토큰. UI의 Authorize 버튼에 `Bearer ` 없이 토큰만 넣는다 */
    private fun bearerScheme(): SecurityScheme =
        SecurityScheme()
            .type(SecurityScheme.Type.HTTP)
            .scheme("bearer")
            .bearerFormat("JWT")

    companion object {
        const val BEARER = "bearer"
    }
}
