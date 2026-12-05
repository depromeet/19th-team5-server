package com.depromeet.core.global.openapi

import com.depromeet.core.global.error.ErrorCode
import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.examples.Example
import io.swagger.v3.oas.models.media.ArraySchema
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses

/**
 * 에러 응답 문서. 실제 응답(GlobalExceptionHandler, ProblemSecurityHandler)과 같은 Problem JSON + `code` 모양이다.
 * 예시는 [ErrorCode]의 상태와 메시지로 만들어서, 코드를 고치면 문서도 같이 바뀐다.
 */
object ErrorResponses {
    const val SCHEMA_NAME = "ErrorResponse"
    private const val PROBLEM_JSON = "application/problem+json"

    fun schema(): Schema<*> =
        ObjectSchema()
            .description("에러 응답 (RFC 9457 Problem Details + code). 프론트는 HTTP 상태가 아니라 code로 분기한다")
            .addProperty("type", StringSchema().example("about:blank"))
            .addProperty("title", StringSchema().description("HTTP 상태 이름").example("Bad Request"))
            .addProperty("status", IntegerSchema().description("HTTP 상태 코드").example(400))
            .addProperty("detail", StringSchema().description("사람이 읽는 설명"))
            .addProperty("instance", StringSchema().description("요청 경로").example("/api/v1/auth/signup"))
            .addProperty("code", StringSchema().description("에러 코드")._enum(ErrorCode.entries.map { it.name }))
            .addProperty(
                "invalidParams",
                ArraySchema()
                    .description("입력 검증 실패(INVALID_REQUEST)일 때만. 틀린 칸과 이유")
                    .items(
                        ObjectSchema()
                            .addProperty("name", StringSchema().example("email"))
                            .addProperty("reason", StringSchema().example("올바른 형식의 이메일 주소여야 합니다")),
                    ),
            ).required(listOf("type", "title", "status", "detail", "code"))

    /** 에러 코드를 상태별 응답으로 묶어 넣는다. 같은 상태가 이미 있으면 예시만 더한다 */
    fun addTo(
        operation: Operation,
        codes: Collection<ErrorCode>,
    ) {
        val responses = operation.responses ?: ApiResponses().also { operation.responses = it }
        codes.groupBy { it.status }.forEach { (status, group) ->
            val key = status.value().toString()
            val response = responses[key] ?: ApiResponse().also { responses.addApiResponse(key, it) }
            val content = response.content ?: Content().also { response.content = it }
            val media =
                content[PROBLEM_JSON]
                    ?: MediaType().schema(Schema<Any>().`$ref`(SCHEMA_NAME)).also { content.addMediaType(PROBLEM_JSON, it) }
            group.forEach { media.addExamples(it.name, Example().summary(it.message).value(exampleOf(it))) }
            response.description = media.examples.keys.joinToString(", ")
        }
        val sorted = responses.toSortedMap()
        responses.clear()
        responses.putAll(sorted)
    }

    private fun exampleOf(code: ErrorCode): Map<String, Any> =
        mapOf(
            "type" to "about:blank",
            "title" to code.status.reasonPhrase,
            "status" to code.status.value(),
            "detail" to code.message,
            "code" to code.name,
        )
}
