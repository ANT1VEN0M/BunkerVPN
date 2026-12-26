package com.v2ray.ang.util

import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.KeyStore
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class HttpUtilSecurityTest {

    @Test
    fun selfSignedCertificateIsRejectedAndTrustedCertificateRequiresMatchingHostname() {
        val tempDir = Files.createTempDirectory("http-util-tls")
        val keyStoreFile = tempDir.resolve("server.p12")
        val server = try {
            createTestServer(keyStoreFile)
        } catch (t: Throwable) {
            deleteRecursively(tempDir)
            throw t
        }

        try {
            val port = server.localPort
            val productionClient = HttpUtil.buildOkHttpClient(
                timeout = 5_000,
                httpPort = 0,
                proxyUsername = null,
                proxyPassword = null,
                followRedirects = true
            )

            // A self-signed server certificate is never trusted by the production client.
            assertThrows(IOException::class.java) {
                productionClient.newCall(
                    Request.Builder().url("https://localhost.test:$port/").build()
                ).execute().use { response ->
                    assertEquals(200, response.code)
                }
            }

            val keyStore = KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(keyStoreFile).use { load(it, "changeit".toCharArray()) }
            }
            val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("test", keyStore.getCertificate("test"))
            }
            val trustManagerFactory = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm()
            ).apply { init(trustStore) }
            val testSslContext = SSLContext.getInstance("TLS").apply {
                init(null, trustManagerFactory.trustManagers, null)
            }
            val testTrustManager = trustManagerFactory.trustManagers
                .filterIsInstance<X509TrustManager>()
                .single()

            // Inject only the test trust anchor; production hostname verification stays intact.
            val trustedClient = productionClient.newBuilder()
                .sslSocketFactory(testSslContext.socketFactory, testTrustManager)
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()
            trustedClient.newCall(
                Request.Builder().url("https://localhost.test:$port/").build()
            ).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body?.string())
            }

            // The certificate is valid for localhost.test only, so connecting by IP must fail.
            assertThrows(IOException::class.java) {
                trustedClient.newCall(
                    Request.Builder().url("https://127.0.0.1:$port/").build()
                ).execute().use { response ->
                    assertEquals(200, response.code)
                }
            }
        } finally {
            server.close()
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun localHttpProxyAuthenticatesWithBasicCredentials() {
        val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket.soTimeout = 10_000
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val serverFailure = AtomicReference<Throwable?>(null)
        val serverThread = Thread {
            try {
                var connections = 0
                while (connections < 2) {
                    serverSocket.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val request = readHttpRequest(socket)
                        requests.add(request)
                        connections++
                        val response = if (connections == 1) {
                            "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                "Proxy-Authenticate: Basic realm=\"test\"\r\n" +
                                "Content-Length: 0\r\n" +
                                "Connection: close\r\n\r\n"
                        } else {
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/plain\r\n" +
                                "Content-Length: 2\r\n" +
                                "Connection: close\r\n\r\n" +
                                "ok"
                        }
                        socket.getOutputStream().apply {
                            write(response.toByteArray(Charsets.ISO_8859_1))
                            flush()
                        }
                    }
                }
            } catch (t: Throwable) {
                serverFailure.set(t)
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val client = HttpUtil.buildOkHttpClient(
                timeout = 5_000,
                httpPort = serverSocket.localPort,
                proxyUsername = "alice",
                proxyPassword = "s3cret",
                followRedirects = true
            )
            client.newCall(
                Request.Builder().url("http://example.invalid/proxy-check").build()
            ).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body?.string())
            }

            serverThread.join(10_000)
            assertFalse(serverThread.isAlive, "proxy test server did not finish")
            assertNull(serverFailure.get(), "proxy test server failed: ${serverFailure.get()}")
            assertEquals(2, requests.size)
            assertFalse(
                requests[0].contains("Proxy-Authorization:", ignoreCase = true),
                "first proxy request must challenge before sending credentials"
            )
            val expectedAuth = "Basic " + Base64.getEncoder()
                .encodeToString("alice:s3cret".toByteArray(Charsets.UTF_8))
            assertTrue(
                requests[1].contains("Proxy-Authorization: $expectedAuth"),
                "authenticated proxy request was expected to carry Basic credentials"
            )
            assertTrue(
                requests[1].startsWith("GET http://example.invalid/proxy-check HTTP/1.1"),
                "proxy request must use absolute-form target"
            )
        } finally {
            runCatching { serverSocket.close() }
            serverThread.join(2_000)
        }
    }

    private inner class TestTlsServer(private val serverSocket: SSLServerSocket) {
        private val failure = AtomicReference<Throwable?>(null)
        private val thread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val socket = try {
                        serverSocket.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    }
                    socket.use { connection ->
                        try {
                            connection.soTimeout = 5_000
                            readHttpRequest(connection)
                            val body = "ok".toByteArray(Charsets.UTF_8)
                            val header = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/plain\r\n" +
                                "Content-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            connection.getOutputStream().apply {
                                write(header.toByteArray(Charsets.ISO_8859_1))
                                write(body)
                                flush()
                            }
                        } catch (_: IOException) {
                            // Expected when the client rejects the certificate or mismatched hostname.
                        }
                    }
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }.apply {
            isDaemon = true
            start()
        }

        val localPort: Int
            get() = serverSocket.localPort

        fun close() {
            runCatching { serverSocket.close() }
            runCatching { thread.join(5_000) }
        }
    }

    private fun createTestServer(keyStoreFile: Path): TestTlsServer {
        val keytool = Paths.get(System.getProperty("java.home"), "bin", "keytool").toString()
        val process = ProcessBuilder(
            keytool,
            "-genkeypair",
            "-alias", "test",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "2",
            "-dname", "CN=localhost.test",
            "-ext", "SAN=dns:localhost.test",
            "-keystore", keyStoreFile.toString(),
            "-storetype", "PKCS12",
            "-storepass", "changeit",
            "-keypass", "changeit",
            "-noprompt"
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        assertEquals(0, exitCode, "keytool failed: $output")

        val keyStore = KeyStore.getInstance("PKCS12").apply {
            Files.newInputStream(keyStoreFile).use { load(it, "changeit".toCharArray()) }
        }
        val keyManagerFactory = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm()
        ).apply { init(keyStore, "changeit".toCharArray()) }
        val serverSslContext = SSLContext.getInstance("TLS").apply {
            init(keyManagerFactory.keyManagers, null, null)
        }
        val serverSocket = serverSslContext.serverSocketFactory.createServerSocket(
            0,
            50,
            InetAddress.getByName("127.0.0.1")
        ) as SSLServerSocket
        return TestTlsServer(serverSocket)
    }

    private fun readHttpRequest(socket: Socket): String {
        val input = socket.getInputStream()
        val buffer = ByteArrayOutputStream()
        var tail = 0
        while (buffer.size() < 64 * 1024) {
            val byte = input.read()
            if (byte < 0) break
            buffer.write(byte)
            tail = (tail shl 8) or byte
            if (tail == 0x0d0a0d0a) break
        }
        return buffer.toByteArray().toString(Charsets.ISO_8859_1)
    }

    private fun deleteRecursively(path: Path) {
        runCatching {
            if (Files.exists(path)) {
                Files.walk(path).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}
