package com.lomo.data.repository

import android.content.Context
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.KotestTemporaryFolder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException

class ShareImageRepositoryImplTest : DataFunSpec() {
    private lateinit var tempFolder: KotestTemporaryFolder
    private lateinit var cacheDir: java.io.File
    private lateinit var repository: ShareImageRepositoryImpl

    init {
        beforeTest {
            tempFolder = KotestTemporaryFolder()
            cacheDir = tempFolder.newFolder("cache")
            val context = mockk<Context>()
            every { context.cacheDir } returns cacheDir
            repository = ShareImageRepositoryImpl(context)
        }

        afterTest {
            tempFolder.cleanup()
        }

        test("given share image writer when stored then writer bytes are persisted in cache file") {
            runTest {
                val expectedBytes = byteArrayOf(4, 5, 6, 7)
                var writerCallCount = 0

                val filePath =
                    repository.storeShareImage(fileNamePrefix = "stream_share") { output ->
                        writerCallCount += 1
                        output.write(expectedBytes)
                    }

                writerCallCount shouldBe 1
                filePath shouldContain "stream_share_"
                java.io.File(filePath).readBytes().toList() shouldContainExactly expectedBytes.toList()
            }
        }

        test("cleaning a full cache leaves an in-progress share writable and keeps only forty finished files") {
            val pending = repository.storeShareImage("stats_share") { output ->
                output.write(42)
                repeat(40) { index ->
                    repository.storeShareImage("memo_$index") { it.write(index) }
                }
                output.write(7)
            }
            File(pending).readBytes().toList() shouldBe listOf<Byte>(42, 7)
            val cached = checkNotNull(File(pending).parentFile?.listFiles())
            cached.size shouldBe 40
            cached.all { it.extension == "png" } shouldBe true
        }

        test("given writer fails after partial output when storing image then partial cache file is removed") {
            runTest {
                val error =
                    shouldThrow<IOException> {
                        repository.storeShareImage(fileNamePrefix = "stream_share") { output ->
                            output.write(byteArrayOf(1, 2, 3))
                            throw IOException("encode failed")
                        }
                    }

                error.message shouldBe "encode failed"
                val sharedCacheFiles =
                    cacheDir
                        .resolve("shared_memos")
                        .listFiles()
                        ?.filter { file -> file.isFile }
                        .orEmpty()
                sharedCacheFiles shouldBe emptyList()
            }
        }
    }
}
