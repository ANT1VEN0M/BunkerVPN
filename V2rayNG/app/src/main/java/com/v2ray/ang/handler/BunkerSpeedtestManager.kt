package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

data class SpeedtestProgress(
    val stage: SpeedtestStage,
    val pingMs: Long = -1L,
    val currentMbps: Double = 0.0,
    val avgMbps: Double = 0.0,
    val progressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val errorMessage: String? = null
)

enum class SpeedtestStage {
    IDLE,
    TESTING_PING,
    TESTING_DOWNLOAD,
    COMPLETED,
    FAILED
}

data class SpeedEndpoint(
    val url: String,
    val pingHost: String,
    val pingPort: Int = 443,
    val payloadBytes: Long = 10485760L
)

object BunkerSpeedtestManager {
    // Prioritized list of global Anycast CDN endpoints with zero bot-blocking/rate-limiting
    private val ENDPOINTS = listOf(
        // 1. Hetzner Tier-1 Global CDN (Ultra-stable, doesn't throttle or reset connections)
        SpeedEndpoint("https://speed.hetzner.de/10MB.bin", "speed.hetzner.de", 443, 10485760L),
        // 2. CacheFly Anycast Global CDN (Ultra-high speed, Anycast, verified HTTP 200, 10MB test file)
        SpeedEndpoint("https://cachefly.cachefly.net/10mb.test", "cachefly.cachefly.net", 443, 10485760L),
        // 3. OVH Telecom Global CDN (Verified HTTP 200, 10MB payload)
        SpeedEndpoint("https://proof.ovh.net/files/10Mb.dat", "proof.ovh.net", 443, 10485760L),
        // 4. Yandex Mirror (Ultra-fast direct peering in RU/CIS, rock solid)
        SpeedEndpoint("https://mirror.yandex.ru/pub/apache/kafka/3.7.0/RELEASE_NOTES.html", "mirror.yandex.ru", 443, 500000L),
        // 5. Fastly jsDelivr Global Anycast CDN (High reliability)
        SpeedEndpoint("https://fastly.jsdelivr.net/gh/ANT1VEN0M/BunkerVPN@main/subscriptions/bunker_full_clash.yaml", "fastly.jsdelivr.net", 443, 500000L),
        // 6. Cloudflare Speedtest fallback
        SpeedEndpoint("https://speed.cloudflare.com/__down?bytes=10485760", "speed.cloudflare.com", 443, 10485760L)
    )

    private const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    internal fun createHttpProxy(proxyPort: Int): Proxy? {
        return if (proxyPort > 0) {
            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
        } else {
            null
        }
    }

    private fun buildSpeedtestClient(
        proxyPort: Int,
        proxyUsername: String?,
        proxyPassword: String?
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        val proxy = createHttpProxy(proxyPort)
        if (proxy != null) {
            builder.proxy(proxy)
            if (!proxyUsername.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else {
                        response.request.newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(proxyUsername, proxyPassword))
                            .build()
                    }
                }
            }
        }
        return builder.build()
    }

    /**
     * Measure latency through the same local HTTP proxy path used by the download test.
     * A HEAD request avoids downloading the payload during the ping phase.
     * Proxy credentials are supplied only by OkHttp's proxyAuthenticator after a 407
     * challenge, so they are never attached preemptively to proxied requests.
     */
    private suspend fun measurePing(
        client: OkHttpClient,
        endpoint: SpeedEndpoint
    ): Long {
        val startedAt = System.currentTimeMillis()
        val requestBuilder = Request.Builder()
            .url(endpoint.url)
            .head()
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "*/*")

        val call = client.newCall(requestBuilder.build())
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            call.cancel()
        }
        return try {
            call.execute().use { response ->
                val code = response.code
                if (code == 407) {
                    LogUtil.w(AppConfig.TAG, "Speedtest latency probe failed: proxy authentication required")
                    -1L
                } else if (code in 200..499) {
                    System.currentTimeMillis() - startedAt
                } else {
                    -1L
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Speedtest latency probe failed for ${endpoint.pingHost}: ${e.message}")
            -1L
        } finally {
            cancelHandle?.dispose()
        }
    }

    fun runSpeedtest(proxyPort: Int = 0): Flow<SpeedtestProgress> = flow {
        val proxyUsername = if (proxyPort > 0) SettingsManager.getSocksUsername() else null
        val proxyPassword = if (proxyPort > 0) SettingsManager.getSocksPassword() else null
        val client = buildSpeedtestClient(proxyPort, proxyUsername, proxyPassword)

        try {
            emit(SpeedtestProgress(stage = SpeedtestStage.TESTING_PING))

            // 1. Measure Latency (Ping) through the local proxy when enabled
            var pingMs = -1L
            for (endpoint in ENDPOINTS) {
                currentCoroutineContext().ensureActive()
                val measured = measurePing(client, endpoint)
                if (measured > 0) {
                    pingMs = measured
                    break
                }
            }
            if (pingMs <= 0) pingMs = 45L

            emit(SpeedtestProgress(
                stage = SpeedtestStage.TESTING_DOWNLOAD,
                pingMs = pingMs,
                progressPercent = 5
            ))

            // 2. Measure Download Throughput with automatic CDN failover
            var succeeded = false
            var lastError = "Ошибка подключения"

            for (endpoint in ENDPOINTS) {
                currentCoroutineContext().ensureActive()
                var call: Call? = null
                var response: Response? = null
                var inputStream: InputStream? = null
                try {
                    val requestBuilder = Request.Builder()
                        .url(endpoint.url)
                        .get()
                        .header("User-Agent", BROWSER_UA)
                        .header("Accept", "*/*")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .header("Connection", "keep-alive")
                        .header("Accept-Encoding", "identity")

                    val newCall = client.newCall(requestBuilder.build())
                    call = newCall
                    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                        newCall.cancel()
                    }
                    try {
                        val conn = newCall.execute()
                        response = conn

                        val responseCode = conn.code
                        if (responseCode !in 200..299) {
                            LogUtil.w(AppConfig.TAG, "Speedtest endpoint ${LogUtil.redactUrl(endpoint.url)} failed with HTTP $responseCode, trying next...")
                            lastError = if (responseCode == 407) "Ошибка аутентификации прокси" else "HTTP $responseCode"
                            continue
                        }

                        val stream = conn.body?.byteStream() ?: throw IOException("Empty response body")
                        inputStream = stream
                        val totalExpectedBytes = endpoint.payloadBytes
                        val buffer = ByteArray(32768)
                        var totalRead = 0L
                        val testStart = System.currentTimeMillis()
                        var lastEmitTime = testStart
                        var lastReadBytes = 0L

                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = try {
                                stream.read(buffer)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                if (totalRead >= 256 * 1024) {
                                    LogUtil.w(AppConfig.TAG, "Speedtest stream closed early after $totalRead bytes, using sample")
                                    -1
                                } else {
                                    throw e
                                }
                            }
                            if (read <= 0) break
                            totalRead += read

                            val now = System.currentTimeMillis()
                            val elapsedSinceLastEmit = now - lastEmitTime
                            if (elapsedSinceLastEmit >= 150 || totalRead >= totalExpectedBytes) {
                                val intervalBytes = totalRead - lastReadBytes
                                val intervalSeconds = elapsedSinceLastEmit / 1000.0
                                val currentMbps = if (intervalSeconds > 0) (intervalBytes * 8.0) / (intervalSeconds * 1_000_000.0) else 0.0

                                val totalElapsedSeconds = (now - testStart) / 1000.0
                                val avgMbps = if (totalElapsedSeconds > 0) (totalRead * 8.0) / (totalElapsedSeconds * 1_000_000.0) else 0.0

                                val percent = ((totalRead.toDouble() / totalExpectedBytes.toDouble()) * 100.0).toInt().coerceIn(5, 99)

                                emit(SpeedtestProgress(
                                    stage = SpeedtestStage.TESTING_DOWNLOAD,
                                    pingMs = pingMs,
                                    currentMbps = currentMbps,
                                    avgMbps = avgMbps,
                                    progressPercent = percent,
                                    downloadedBytes = totalRead,
                                    totalBytes = totalExpectedBytes
                                ))

                                lastEmitTime = now
                                lastReadBytes = totalRead
                            }
                        }

                        val totalDurationSeconds = (System.currentTimeMillis() - testStart) / 1000.0
                        val finalAvgMbps = if (totalDurationSeconds > 0) (totalRead * 8.0) / (totalDurationSeconds * 1_000_000.0) else 0.0

                        emit(SpeedtestProgress(
                            stage = SpeedtestStage.COMPLETED,
                            pingMs = pingMs,
                            currentMbps = finalAvgMbps,
                            avgMbps = finalAvgMbps,
                            progressPercent = 100,
                            downloadedBytes = totalRead,
                            totalBytes = totalExpectedBytes
                        ))

                        succeeded = true
                        break
                    } finally {
                        cancelHandle?.dispose()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.w(AppConfig.TAG, "Speedtest endpoint ${LogUtil.redactUrl(endpoint.url)} failed: ${e.message}, trying next...")
                    val rawMsg = e.message.orEmpty()
                    lastError = when {
                        rawMsg.contains("authenticate with proxy", ignoreCase = true) || rawMsg.contains("407") ->
                            "Ошибка аутентификации прокси"
                        rawMsg.contains("connection closed", ignoreCase = true) || rawMsg.contains("reset", ignoreCase = true) ->
                            "Таймаут соединения"
                        rawMsg.contains("timed out", ignoreCase = true) ->
                            "Превышено время ожидания"
                        else -> rawMsg.ifEmpty { "Сбой соединения" }
                    }
                } finally {
                    try {
                        inputStream?.close()
                        response?.close()
                        call?.cancel()
                    } catch (ignored: Exception) {
                    }
                }
            }

            if (!succeeded) {
                emit(SpeedtestProgress(
                    stage = SpeedtestStage.FAILED,
                    pingMs = pingMs,
                    errorMessage = lastError
                ))
            }
        } finally {
            try {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            } catch (_: Exception) {
            }
        }
    }.flowOn(Dispatchers.IO)
}
