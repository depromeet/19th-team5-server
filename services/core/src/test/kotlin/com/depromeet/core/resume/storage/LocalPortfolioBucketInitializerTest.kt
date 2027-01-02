package com.depromeet.core.resume.storage

import com.depromeet.core.global.storage.PortfolioStorageProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.DefaultApplicationArguments
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.net.URI

/** local 프로필이 SeaweedFS에 버킷과 CORS를 만든다 (ADR-0045). 실제 SeaweedFS 컨테이너로 확인한다 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalPortfolioBucketInitializerTest {
    private val container = SeaweedFsContainer()
    private lateinit var endpoint: String

    private fun client(endpoint: String) =
        S3Client
            .builder()
            .endpointOverride(URI.create(endpoint))
            .region(Region.US_EAST_1)
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(SeaweedFsContainer.ACCESS_KEY, SeaweedFsContainer.SECRET_KEY),
                ),
            ).forcePathStyle(true)
            .build()

    private fun properties(
        bucket: String,
        endpoint: String,
        origins: List<String> = listOf("http://localhost:3000"),
    ) = PortfolioStorageProperties(bucket = bucket, endpoint = endpoint, pathStyle = true, corsAllowedOrigins = origins)

    @BeforeAll
    fun start() {
        container.start()
        endpoint = container.s3Endpoint
        client(endpoint).use { s3 ->
            val deadline = System.currentTimeMillis() + 60_000
            while (true) {
                try {
                    s3.listBuckets()
                    break
                } catch (e: Exception) {
                    check(System.currentTimeMillis() < deadline) { "SeaweedFS가 60초 안에 준비되지 않았다: $e" }
                    Thread.sleep(500)
                }
            }
        }
    }

    @AfterAll
    fun stop() {
        container.stop()
    }

    @Test
    fun `버킷이 없으면 만들고 CORS를 설정한다`() {
        client(endpoint).use { s3 ->
            LocalPortfolioBucketInitializer(s3, properties("init-a", endpoint)).ensure()

            assertThat(s3.listBuckets().buckets().map { it.name() }).contains("init-a")
            val rule = s3.getBucketCors { it.bucket("init-a") }.corsRules().single()
            assertThat(rule.allowedOrigins()).containsExactly("http://localhost:3000")
            assertThat(rule.allowedMethods()).containsExactlyInAnyOrder("PUT", "GET")
        }
    }

    @Test
    fun `여러 번 불러도 같고 허용 origin이 바뀌면 CORS를 다시 맞춘다`() {
        client(endpoint).use { s3 ->
            LocalPortfolioBucketInitializer(s3, properties("init-b", endpoint)).ensure()
            LocalPortfolioBucketInitializer(s3, properties("init-b", endpoint)).ensure()
            assertThat(s3.listBuckets().buckets().count { it.name() == "init-b" }).isEqualTo(1)

            LocalPortfolioBucketInitializer(s3, properties("init-b", endpoint, listOf("http://localhost:5173"))).ensure()
            val rule = s3.getBucketCors { it.bucket("init-b") }.corsRules().single()
            assertThat(rule.allowedOrigins()).containsExactly("http://localhost:5173")
        }
    }

    @Test
    fun `허용 origin이 없으면 버킷만 만든다`() {
        client(endpoint).use { s3 ->
            LocalPortfolioBucketInitializer(s3, properties("init-c", endpoint, origins = emptyList())).ensure()
            assertThat(s3.listBuckets().buckets().map { it.name() }).contains("init-c")
        }
    }

    @Test
    fun `로컬 S3가 꺼져 있어도 core 기동은 막지 않는다`() {
        val unreachable = "http://localhost:1"
        client(unreachable).use { s3 ->
            assertThatCode {
                LocalPortfolioBucketInitializer(s3, properties("init-d", unreachable)).run(DefaultApplicationArguments())
            }.doesNotThrowAnyException()
        }
    }
}
