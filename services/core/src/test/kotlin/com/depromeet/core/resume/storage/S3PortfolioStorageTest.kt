package com.depromeet.core.resume.storage

import com.depromeet.core.global.storage.PortfolioStorageProperties
import com.depromeet.core.global.storage.PresignedUpload
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/** S3PortfolioStorage를 실제 SeaweedFS에 붙여 본다. 서비스가 기대는 동작(ADR-0044)을 어댑터 단위로 확인한다 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3PortfolioStorageTest {
    private val container = SeaweedFsContainer()
    private val http = HttpClient.newHttpClient()
    private val bucket = "portfolio-adapter"
    private lateinit var s3: S3Client
    private lateinit var storage: S3PortfolioStorage

    private fun pdf(size: Int) = "%PDF-".toByteArray() + ByteArray(size - 5) { (it % 251).toByte() }

    @BeforeAll
    fun start() {
        container.start()
        val internal = container.s3Endpoint
        val properties =
            PortfolioStorageProperties(
                bucket = bucket,
                region = "us-east-1",
                endpoint = internal,
                // 브라우저가 보는 주소를 내부 주소와 다르게 둬서 서명 호스트가 공개 주소인지 확인한다
                publicEndpoint = container.publicS3Endpoint,
                pathStyle = true,
                accessKey = SeaweedFsContainer.ACCESS_KEY,
                secretKey = SeaweedFsContainer.SECRET_KEY,
            )
        val credentials =
            StaticCredentialsProvider.create(
                AwsBasicCredentials.create(SeaweedFsContainer.ACCESS_KEY, SeaweedFsContainer.SECRET_KEY),
            )
        s3 =
            S3Client
                .builder()
                .endpointOverride(URI.create(internal))
                .region(Region.US_EAST_1)
                .credentialsProvider(credentials)
                .forcePathStyle(true)
                .build()
        val presigner =
            S3Presigner
                .builder()
                .endpointOverride(URI.create(properties.publicEndpoint!!))
                .region(Region.US_EAST_1)
                .credentialsProvider(credentials)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build()
        storage = S3PortfolioStorage(s3, presigner, PortfolioProperties(), properties)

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
        s3.createBucket { it.bucket(bucket) }
    }

    @AfterAll
    fun stop() {
        s3.close()
        container.stop()
    }

    private fun put(
        upload: PresignedUpload,
        body: ByteArray,
    ): Int {
        val request = HttpRequest.newBuilder(URI.create(upload.url)).PUT(HttpRequest.BodyPublishers.ofByteArray(body))
        upload.headers.forEach { (k, v) -> request.header(k, v) }
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    @Test
    fun `업로드 URL은 공개 주소로 서명되고 선언한 크기만 받는다`() {
        val upload = storage.presignUpload("portfolios/7/up.pdf", 2048)

        assertThat(URI.create(upload.url).host).isEqualTo(container.publicS3Host)
        assertThat(upload.method).isEqualTo("PUT")
        assertThat(upload.headers).containsEntry("Content-Type", "application/pdf")
        assertThat(upload.expiresAt).isBetween(Instant.now().plusSeconds(240), Instant.now().plusSeconds(305))
        assertThat(put(upload, pdf(2049))).isEqualTo(403)
        assertThat(put(upload, pdf(2048))).isEqualTo(200)
    }

    @Test
    fun `올린 뒤 inspect는 크기와 PDF 여부를 알려준다`() {
        val upload = storage.presignUpload("portfolios/7/ok.pdf", 3000)
        put(upload, pdf(3000))

        val stored = storage.inspect("portfolios/7/ok.pdf")!!
        assertThat(stored.sizeBytes).isEqualTo(3000)
        assertThat(stored.head).isEqualTo("%PDF-".toByteArray())
        assertThat(stored.looksLikePdf).isTrue()
    }

    @Test
    fun `PDF가 아닌 내용은 looksLikePdf가 거짓이다`() {
        s3.putObject(
            {
                it.bucket(bucket).key("portfolios/7/fake.pdf")
            },
            software.amazon.awssdk.core.sync.RequestBody
                .fromBytes("<html>가짜</html>".toByteArray()),
        )

        val stored = storage.inspect("portfolios/7/fake.pdf")!!
        assertThat(stored.looksLikePdf).isFalse()
    }

    @Test
    fun `객체가 없으면 inspect는 null이다`() {
        assertThat(storage.inspect("portfolios/7/none.pdf")).isNull()
    }

    @Test
    fun `검증한 버전이면 복사하고, 그 사이 같은 URL로 다시 올렸으면 복사하지 않는다`() {
        val upload = storage.presignUpload("portfolio-uploads/7/cp.pdf", 1000)
        put(upload, pdf(1000))
        val verified = storage.inspect("portfolio-uploads/7/cp.pdf")!!

        assertThat(storage.copyIfUnchanged("portfolio-uploads/7/cp.pdf", "portfolios/7/cp.pdf", verified.etag)).isTrue()
        assertThat(storage.inspect("portfolios/7/cp.pdf")!!.sizeBytes).isEqualTo(1000)

        // 같은 업로드 URL로 다른 내용을 다시 올린다. 완료 키는 그대로이고, 옛 etag로는 복사되지 않는다
        put(upload, "<html>".toByteArray() + ByteArray(994))
        assertThat(storage.copyIfUnchanged("portfolio-uploads/7/cp.pdf", "portfolios/7/cp2.pdf", verified.etag)).isFalse()
        assertThat(storage.inspect("portfolios/7/cp2.pdf")).isNull()
        assertThat(storage.inspect("portfolios/7/cp.pdf")!!.looksLikePdf).isTrue()
    }

    @Test
    fun `5바이트보다 작은 객체와 빈 객체도 던지지 않는다`() {
        s3.putObject(
            {
                it.bucket(bucket).key("portfolios/7/tiny.pdf")
            },
            software.amazon.awssdk.core.sync.RequestBody
                .fromBytes("%PD".toByteArray()),
        )
        s3.putObject(
            { it.bucket(bucket).key("portfolios/7/empty.pdf") },
            software.amazon.awssdk.core.sync.RequestBody
                .empty(),
        )

        val tiny = storage.inspect("portfolios/7/tiny.pdf")!!
        assertThat(tiny.sizeBytes).isEqualTo(3)
        assertThat(tiny.looksLikePdf).isFalse()
        val empty = storage.inspect("portfolios/7/empty.pdf")!!
        assertThat(empty.sizeBytes).isEqualTo(0)
        assertThat(empty.looksLikePdf).isFalse()
    }

    @Test
    fun `면접관의 남은 열람 시간이 S3 서명에 반영된다`() {
        val download = storage.presignDownload("portfolios/example.pdf", "example.pdf", Duration.ofSeconds(9))
        assertThat(URI.create(download.url).rawQuery.split("&")).contains("X-Amz-Expires=9")
    }

    @Test
    fun `읽기 URL로 내려받으면 한글 파일 이름이 Content-Disposition에 실린다`() {
        put(storage.presignUpload("portfolios/7/dl.pdf", 1500), pdf(1500))

        val download = storage.presignDownload("portfolios/7/dl.pdf", "내 이력서 (최종)*.pdf")
        val response =
            http.send(HttpRequest.newBuilder(URI.create(download.url)).GET().build(), HttpResponse.BodyHandlers.ofByteArray())

        assertThat(URI.create(download.url).host).isEqualTo(container.publicS3Host)
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.body()).hasSize(1500)
        assertThat(response.headers().firstValue("Content-Type").orElse("")).isEqualTo("application/pdf")
        val disposition = response.headers().firstValue("Content-Disposition").orElseThrow()
        assertThat(disposition).startsWith("inline; filename*=UTF-8''")
        assertThat(URLDecoder.decode(disposition.substringAfter("UTF-8''"), Charsets.UTF_8)).isEqualTo("내 이력서 (최종)*.pdf")
        assertThat(download.expiresAt).isAfter(Instant.now().plus(Duration.ofMinutes(4)))
    }

    @Test
    fun `Content-Disposition은 따옴표와 비ASCII를 퍼센트 인코딩한다`() {
        val header = S3PortfolioStorage.contentDisposition("a\"b 가*'(1).pdf")
        assertThat(header).isEqualTo("inline; filename*=UTF-8''a%22b%20%EA%B0%80%2A%27%281%29.pdf")
    }

    @Test
    fun `여러 객체를 지우고 없는 키가 섞여 있어도 던지지 않는다`() {
        put(storage.presignUpload("portfolios/7/d1.pdf", 1200), pdf(1200))
        put(storage.presignUpload("portfolios/7/d2.pdf", 1200), pdf(1200))

        storage.deleteQuietly(listOf("portfolios/7/d1.pdf", "portfolios/7/d2.pdf", "portfolios/7/never.pdf"))

        assertThat(storage.inspect("portfolios/7/d1.pdf")).isNull()
        assertThat(storage.inspect("portfolios/7/d2.pdf")).isNull()
        storage.deleteQuietly(emptyList())
    }

    @Test
    fun `저장소에 닿지 않아도 삭제는 던지지 않는다`() {
        val broken =
            S3Client
                .builder()
                .endpointOverride(URI.create("http://localhost:1"))
                .region(Region.US_EAST_1)
                .credentialsProvider(
                    StaticCredentialsProvider.create(AwsBasicCredentials.create("a", "b")),
                ).forcePathStyle(true)
                .build()
        val unreachable =
            S3PortfolioStorage(
                broken,
                S3Presigner
                    .builder()
                    .region(Region.US_EAST_1)
                    .credentialsProvider(
                        StaticCredentialsProvider.create(AwsBasicCredentials.create("a", "b")),
                    ).build(),
                PortfolioProperties(),
                PortfolioStorageProperties(bucket = bucket),
            )

        unreachable.deleteQuietly(listOf("portfolios/7/x.pdf"))
    }
}
