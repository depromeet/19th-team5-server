package com.depromeet.core.auth

import com.depromeet.core.TEST_PRIVACY_VERSION
import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.token.RefreshTokenIssuer
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

/**
 * 실험: 재사용 감지가 커넥션 풀을 바닥내는지 잰다. 결과와 해석은 docs/experiments/2026-11-30-auth-refresh-reuse-connection-pool.md
 * 통과·실패를 가리는 테스트가 아니라 숫자를 재서 build/pool-experiment/에 남긴다. 환경 변수가 없으면 건너뛴다.
 *
 * 실행: POOL_EXPERIMENT=true POOL_EXPERIMENT_LABEL=after ./gradlew test --tests '*ConnectionPoolExperimentTest' --rerun
 *
 * 설정은 기본값 그대로다 (Hikari 풀 10개, 연결 대기 30초). 진짜 HTTP 서버를 띄우고 요청을 동시에 보낸다.
 * - DIFFERENT: 서로 다른 옛 토큰 N개를 동시에 보낸다 (훔친 토큰 여러 개)
 * - SAME: 같은 옛 토큰 하나를 N번 동시에 보낸다
 * 재사용 요청을 보내고 0.3초 뒤에 상관없는 로그인 1건을 보내 다른 사용자도 막히는지 본다.
 * 0.05초마다 풀 상태(사용 중, 대기 중인 스레드 수)를 기록한다.
 */
@EnabledIfEnvironmentVariable(named = "POOL_EXPERIMENT", matches = "true")
@Import(TestcontainersConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConnectionPoolExperimentTest {
    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var dataSource: DataSource

    @Value("\${local.server.port}")
    var port: Int = 0

    private val httpExecutor = Executors.newFixedThreadPool(64)

    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .executor(httpExecutor)
            .build()

    private val label = System.getenv("POOL_EXPERIMENT_LABEL") ?: "before"

    @AfterEach
    fun closeHttp() {
        http.close()
        httpExecutor.shutdownNow()
    }

    @Test
    fun `재사용 감지 동시 요청이 커넥션 풀에 주는 영향`() {
        val pool = dataSource.unwrap(HikariDataSource::class.java)
        val report = StringBuilder()
        report.appendLine("# 커넥션 풀 실험 ($label)")
        report.appendLine()
        report.appendLine("풀 최대 ${pool.maximumPoolSize}개, 연결 대기 ${pool.connectionTimeout}ms")
        report.appendLine()
        report.appendLine(
            "| 방식 | 동시 요청 | 걸린 시간(초) | 응답 | 가장 느린 재사용 요청(초) | 로그인 1건(초) | 로그인 응답 | 풀 사용 중 최대 | 풀 대기 스레드 최대 | 풀이 꽉 찬 시간(초) | 폐기 안 된 피해자 토큰 |",
        )
        report.appendLine("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")

        val timelines = StringBuilder("mode,n,ms,active,idle,waiting\n")
        for (mode in listOf("DIFFERENT", "SAME")) {
            for (n in listOf(1, 5, 9, 10, 20)) {
                val r = runScenario(mode, n, pool)
                report.appendLine(
                    "| $mode | $n | ${sec(r.wallMs)} | ${r.statuses} | ${sec(r.slowestReuseMs)} | ${sec(r.loginMs)} | ${r.loginStatus} | " +
                        "${r.maxActive} | ${r.maxWaiting} | ${sec(r.fullMs)} | ${r.aliveVictimTokens} |",
                )
                r.samples.forEach { timelines.appendLine("$mode,$n,${it.ms},${it.active},${it.idle},${it.waiting}") }
                println(report.lines().last { it.isNotBlank() })
            }
        }

        val dir = File("build/pool-experiment").apply { mkdirs() }
        File(dir, "$label.md").writeText(report.toString())
        File(dir, "$label-timeline.csv").writeText(timelines.toString())
        println(report)
    }

    private fun runScenario(
        mode: String,
        n: Int,
        pool: HikariDataSource,
    ): Result {
        waitUntilIdle(pool)
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")

        // 준비: 옛 토큰을 만든다. 한 번 재발급해 ROTATED로 만들고, 10초 유예가 지나도록 폐기 시각을 1분 전으로 옮긴다
        val stolen =
            when (mode) {
                "DIFFERENT" -> (1..n).map { staleToken(signup("victim$it@example.com")) }
                else -> staleToken(signup("victim@example.com")).let { one -> List(n) { one } }
            }
        signup("bystander@example.com")

        val sampling = AtomicBoolean(true)
        val samples = mutableListOf<Sample>()
        val start = System.nanoTime()
        val sampler =
            Thread {
                while (sampling.get()) {
                    val mx = pool.hikariPoolMXBean
                    synchronized(samples) {
                        samples += Sample(elapsedMs(start), mx.activeConnections, mx.idleConnections, mx.threadsAwaitingConnection)
                    }
                    Thread.sleep(50)
                }
            }.apply { start() }

        // 요청마다 스레드 하나. 공용 풀을 쓰면 동시에 다 출발하지 못한다
        val callers = Executors.newFixedThreadPool(n + 1)
        val reuseResults: List<Timed>
        val loginResult: Timed
        val wallMs: Long
        // 요청이 실패해도 샘플러와 호출 스레드는 정리한다
        try {
            val ready = CountDownLatch(n + 1)
            val gate = CountDownLatch(1)
            val reuse =
                stolen.map { token ->
                    CompletableFuture.supplyAsync({
                        ready.countDown()
                        gate.await()
                        timed { post("/api/v1/auth/reissue", cookie = token) }
                    }, callers)
                }
            val login =
                CompletableFuture.supplyAsync({
                    ready.countDown()
                    gate.await()
                    Thread.sleep(300)
                    timed { post("/api/v1/auth/login", body = """{"email":"bystander@example.com","password":"abcd1234"}""") }
                }, callers)
            ready.await()
            gate.countDown()

            reuseResults = reuse.map { it.join() }
            loginResult = login.join()
            wallMs = elapsedMs(start)
        } finally {
            sampling.set(false)
            sampler.join()
            callers.shutdownNow()
        }

        val statuses =
            reuseResults
                .groupingBy { it.status }
                .eachCount()
                .toSortedMap()
                .entries
                .joinToString(" ") { "${it.key}×${it.value}" }
        val full = synchronized(samples) { samples.toList() }
        // 재사용 감지가 제대로 됐다면 피해자 묶음에 살아 있는 토큰이 없어야 한다
        val aliveVictimTokens =
            jdbc.queryForObject(
                "SELECT count(*) FROM refresh_token t JOIN member m ON m.id = t.member_id WHERE m.email LIKE 'victim%' AND t.revoked_at IS NULL",
                Int::class.java,
            ) ?: -1
        return Result(
            aliveVictimTokens = aliveVictimTokens,
            wallMs = wallMs,
            statuses = statuses,
            slowestReuseMs = reuseResults.maxOf { it.ms },
            loginMs = loginResult.ms,
            loginStatus = loginResult.status,
            maxActive = full.maxOfOrNull { it.active } ?: 0,
            maxWaiting = full.maxOfOrNull { it.waiting } ?: 0,
            fullMs = full.count { it.active >= pool.maximumPoolSize && it.waiting > 0 } * 50L,
            samples = full,
        )
    }

    private fun signup(email: String): String {
        check(
            post("/api/v1/auth/email-verifications", body = """{"email":"$email","purpose":"SIGNUP"}""").statusCode() == 204,
        ) { "인증코드 발송 실패" }
        val confirm = post("/api/v1/auth/email-verifications/confirm", body = """{"email":"$email","purpose":"SIGNUP","code":"111111"}""")
        check(confirm.statusCode() == 200) { "인증코드 확인 실패: ${confirm.statusCode()} ${confirm.body()}" }
        val token = Regex("\"verificationToken\":\"([^\"]+)\"").find(confirm.body())!!.groupValues[1]
        val res = post("/api/v1/auth/signup", body = """{"email":"$email","password":"abcd1234","verificationToken":"$token","privacyConsent":{"agreed":true,"version":"$TEST_PRIVACY_VERSION"}}""")
        check(res.statusCode() == 201) { "가입 실패: ${res.statusCode()} ${res.body()}" }
        return cookieOf(res)
    }

    private fun staleToken(token: String): String {
        val res = post("/api/v1/auth/reissue", cookie = token)
        check(res.statusCode() == 200) { "재발급 실패: ${res.statusCode()} ${res.body()}" }
        jdbc.update(
            "UPDATE refresh_token SET revoked_at = ? WHERE token_hash = ?",
            Timestamp.from(Instant.now().minusSeconds(60)),
            RefreshTokenIssuer.hash(token),
        )
        return token
    }

    private fun post(
        path: String,
        body: String? = null,
        cookie: String? = null,
    ): HttpResponse<String> {
        val builder =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$path"))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .POST(body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        cookie?.let { builder.header("Cookie", "refresh_token=$it") }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun timed(call: () -> HttpResponse<String>): Timed {
        val t = System.nanoTime()
        val res = call()
        val code = Regex("\"code\"\\s*:\\s*\"([A-Z_]+)\"").find(res.body())?.groupValues?.get(1)
        return Timed(listOfNotNull(res.statusCode().toString(), code).joinToString(" "), elapsedMs(t))
    }

    private fun cookieOf(res: HttpResponse<String>): String =
        res.headers().allValues("Set-Cookie").firstNotNullOf { Regex("refresh_token=([^;]+)").find(it)?.groupValues?.get(1) }

    private fun waitUntilIdle(pool: HikariDataSource) {
        repeat(600) {
            if (pool.hikariPoolMXBean.activeConnections == 0) return
            Thread.sleep(100)
        }
    }

    private fun elapsedMs(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000

    private fun sec(ms: Long) = "%.1f".format(ms / 1000.0)

    data class Sample(
        val ms: Long,
        val active: Int,
        val idle: Int,
        val waiting: Int,
    )

    data class Timed(
        val status: String,
        val ms: Long,
    )

    data class Result(
        val aliveVictimTokens: Int,
        val wallMs: Long,
        val statuses: String,
        val slowestReuseMs: Long,
        val loginMs: Long,
        val loginStatus: String,
        val maxActive: Int,
        val maxWaiting: Int,
        val fullMs: Long,
        val samples: List<Sample>,
    )
}
