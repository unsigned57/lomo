package com.lomo.data.repository

import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.repository.AppUpdateTransportLifecycleRepository
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import java.nio.file.Files

class AppUpdateTransportOwnerTest : DataFunSpec() {
    init {
        test("given app update transport owner when closed then owned ktor client is closed") {
            val httpClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = ByteReadChannel.Empty,
                            status = HttpStatusCode.OK,
                        )
                    },
                )
            val owner = AppUpdateTransportOwner(httpClient)

            owner.close()

            httpClient.coroutineContext.isActive.shouldBeFalse()
        }

        test("given existing downloader when owner closes then later download uses a rebuilt live client") {
            runTest {
                var nextClientId = 0
                val requestedPaths = mutableListOf<String>()
                val clients = mutableListOf<HttpClient>()
                val owner =
                    AppUpdateTransportOwner(
                        httpClientFactory = {
                            val clientId = nextClientId++
                            HttpClient(
                                MockEngine { request ->
                                    requestedPaths += "$clientId:${request.url.encodedPath}"
                                    respond(
                                        content = ByteReadChannel("apk-$clientId".encodeToByteArray()),
                                        status = HttpStatusCode.OK,
                                        headers = headersOf(HttpHeaders.ContentLength, "5"),
                                    )
                                },
                            ).also(clients::add)
                        },
                    )
                val downloader = owner.createDownloader()
                val firstOutputFile = Files.createTempFile("first-update-client", ".apk").toFile()
                val secondOutputFile = Files.createTempFile("rebuilt-update-client", ".apk").toFile()

                downloader.download(
                    downloadUrl = "https://updates.example/first.apk",
                    outputFile = firstOutputFile,
                    onProgress = {},
                )
                owner.closeUpdateTransport()
                downloader.download(
                    downloadUrl = "https://updates.example/second.apk",
                    outputFile = secondOutputFile,
                    onProgress = {},
                )

                clients.size shouldBe 2
                clients.first().coroutineContext.isActive.shouldBeFalse()
                clients.last().coroutineContext.isActive.shouldBeTrue()
                requestedPaths shouldBe listOf("0:/first.apk", "1:/second.apk")
                firstOutputFile.readText() shouldBe "apk-0"
                secondOutputFile.readText() shouldBe "apk-1"
            }
        }

        test("given active download when owner closes then client remains live until the download finishes") {
            runTest {
                val responseAllowed = CompletableDeferred<Unit>()
                val requestStarted = CompletableDeferred<Unit>()
                val httpClient =
                    HttpClient(
                        MockEngine {
                            requestStarted.complete(Unit)
                            responseAllowed.await()
                            respond(
                                content = ByteReadChannel("apk".encodeToByteArray()),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentLength, "3"),
                            )
                        },
                    )
                val owner = AppUpdateTransportOwner(httpClient)
                val downloader = owner.createDownloader()
                val outputFile = Files.createTempFile("active-update-client", ".apk").toFile()

                val downloadJob =
                    async {
                        downloader.download(
                            downloadUrl = "https://updates.example/active.apk",
                            outputFile = outputFile,
                            onProgress = {},
                        )
                    }
                requestStarted.await()

                owner.closeUpdateTransport()

                httpClient.coroutineContext.isActive.shouldBeTrue()
                responseAllowed.complete(Unit)
                downloadJob.await()
                httpClient.coroutineContext.isActive.shouldBeFalse()
                outputFile.readText() shouldBe "apk"
            }
        }

        test("given domain lifecycle contract when closed then it closes the same update transport owner") {
            val httpClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = ByteReadChannel.Empty,
                            status = HttpStatusCode.OK,
                        )
                    },
                )
            val owner: AppUpdateTransportLifecycleRepository = AppUpdateTransportOwner(httpClient)

            owner.closeUpdateTransport()

            httpClient.coroutineContext.isActive.shouldBeFalse()
        }
    }
}
