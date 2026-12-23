package com.lomo.app.feature.image

import android.app.ActivityManager
import android.content.Context
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import java.nio.file.Files

class LomoImageLoaderConfigTest : AppFunSpec() {
    init {
        test("image memory cache respects small heaps and caps larger heaps at 32 MiB") {
            val context = mockk<Context>()
            val activityManager = mockk<ActivityManager>()
            every { context.getSystemService(ActivityManager::class.java) } returns activityManager

            every { activityManager.memoryClass } returns 64
            lomoImageMemoryCache(context).maxSize shouldBe 16L * 1024 * 1024

            every { activityManager.memoryClass } returns 512
            lomoImageMemoryCache(context).maxSize shouldBe 32L * 1024 * 1024
        }

        test("lomoImageDiskCache configures the documented byte budget") {
            val cacheDir = Files.createTempDirectory("lomo-disk-cache").toFile()

            val diskCache = lomoImageDiskCache(cacheDir)

            diskCache.maxSize shouldBe LOMO_IMAGE_DISK_CACHE_BYTES
        }

        test("lomo image decoder coroutine context is non-null") {
            lomoImageDecoderCoroutineContext(Dispatchers.IO) shouldNotBe null
        }

        test("lomo image fetcher coroutine context is non-null") {
            lomoImageFetcherCoroutineContext(Dispatchers.IO) shouldNotBe null
        }
    }
}
