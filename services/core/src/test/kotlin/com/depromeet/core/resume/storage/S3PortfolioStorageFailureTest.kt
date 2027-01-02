package com.depromeet.core.resume.storage

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.depromeet.core.global.storage.PortfolioStorageProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.ResponseBytes
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CopyObjectRequest
import software.amazon.awssdk.services.s3.model.CopyObjectResponse
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectResponse
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.S3Error
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.presigner.S3Presigner

/**
 * 실제 S3로는 만들기 어려운 응답(경합으로 사라진 객체의 404, 200 응답 안의 키별 삭제 오류)을 가짜 클라이언트로 재현한다.
 * 컨테이너 없이 돈다. 실제 S3와의 동작은 [S3PortfolioStorageTest]가 본다.
 */
class S3PortfolioStorageFailureTest {
    private val bucket = "portfolio-failure"
    private val logs = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(S3PortfolioStorage::class.java) as Logger

    @BeforeEach
    fun attachLog() {
        logs.start()
        logger.addAppender(logs)
    }

    @AfterEach
    fun detachLog() {
        logger.detachAppender(logs)
        logs.stop()
    }

    /** 서명은 로컬 계산이라 네트워크가 필요 없다. 이 테스트는 서명 URL을 쓰지 않는다 */
    private val presigner: S3Presigner =
        S3Presigner
            .builder()
            .region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("a", "b")))
            .build()

    private fun storage(client: S3Client) =
        S3PortfolioStorage(client, presigner, PortfolioProperties(), PortfolioStorageProperties(bucket = bucket))

    private fun s3Error(
        status: Int,
        code: String,
    ): S3Exception =
        S3Exception
            .builder()
            .statusCode(status)
            .message(code)
            .build() as S3Exception

    /** 안 쓰는 호출은 SDK 기본 구현(UnsupportedOperationException)이 막는다 */
    private abstract class StubClient : S3Client {
        override fun serviceName() = "s3"

        override fun close() {}
    }

    private fun head(size: Long = 1000) =
        HeadObjectResponse
            .builder()
            .contentLength(size)
            .eTag("\"v1\"")
            .build()

    @Test
    fun `읽는 도중 객체가 지워져 404가 나면 inspect는 null이다`() {
        val client =
            object : StubClient() {
                override fun headObject(request: HeadObjectRequest) = head()

                override fun getObjectAsBytes(request: GetObjectRequest): ResponseBytes<GetObjectResponse> =
                    throw NoSuchKeyException
                        .builder()
                        .statusCode(404)
                        .message("gone")
                        .build()
            }

        assertThat(storage(client).inspect("portfolio-uploads/7/a.pdf")).isNull()
    }

    @Test
    fun `읽는 도중 404와 412가 아닌 오류는 inspect가 그대로 던진다`() {
        val client =
            object : StubClient() {
                override fun headObject(request: HeadObjectRequest) = head()

                override fun getObjectAsBytes(request: GetObjectRequest): ResponseBytes<GetObjectResponse> =
                    throw s3Error(500, "InternalError")
            }

        assertThatThrownBy { storage(client).inspect("portfolio-uploads/7/a.pdf") }.isInstanceOf(S3Exception::class.java)
    }

    @Test
    fun `복사하려는 순간 원본이 지워져 404가 나면 복사하지 않고 false다`() {
        val client =
            object : StubClient() {
                override fun copyObject(request: CopyObjectRequest): CopyObjectResponse = throw s3Error(404, "NoSuchKey")
            }

        assertThat(storage(client).copyIfUnchanged("portfolio-uploads/7/a.pdf", "portfolios/7/a.pdf", "\"v1\"")).isFalse()
    }

    @Test
    fun `복사 중 404와 412가 아닌 오류는 그대로 던진다`() {
        val client =
            object : StubClient() {
                override fun copyObject(request: CopyObjectRequest): CopyObjectResponse = throw s3Error(500, "InternalError")
            }

        assertThatThrownBy { storage(client).copyIfUnchanged("portfolio-uploads/7/a.pdf", "portfolios/7/a.pdf", "\"v1\"") }
            .isInstanceOf(S3Exception::class.java)
    }

    @Test
    fun `삭제 응답이 200이어도 키별 오류는 키와 코드를 경고로 남기고 던지지 않는다`() {
        val client =
            object : StubClient() {
                override fun deleteObjects(request: DeleteObjectsRequest): DeleteObjectsResponse =
                    DeleteObjectsResponse
                        .builder()
                        .errors(
                            S3Error
                                .builder()
                                .key("portfolios/7/a.pdf")
                                .code("AccessDenied")
                                .message("denied")
                                .build(),
                            S3Error
                                .builder()
                                .key("portfolios/7/b.pdf")
                                .code("InternalError")
                                .message("retry")
                                .build(),
                        ).build()
            }

        storage(client).deleteQuietly(listOf("portfolios/7/a.pdf", "portfolios/7/b.pdf", "portfolios/7/c.pdf"))

        val warnings = logs.list.filter { it.level.toString() == "WARN" }.map { it.formattedMessage }
        assertThat(warnings).hasSize(2)
        assertThat(warnings[0]).contains("portfolios/7/a.pdf", "AccessDenied")
        assertThat(warnings[1]).contains("portfolios/7/b.pdf", "InternalError")
    }

    @Test
    fun `삭제 응답에 오류가 없으면 경고를 남기지 않는다`() {
        val client =
            object : StubClient() {
                override fun deleteObjects(request: DeleteObjectsRequest): DeleteObjectsResponse = DeleteObjectsResponse.builder().build()
            }

        storage(client).deleteQuietly(listOf("portfolios/7/a.pdf"))

        assertThat(logs.list).isEmpty()
    }
}
