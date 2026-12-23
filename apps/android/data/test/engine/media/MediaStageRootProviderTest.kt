package com.lomo.data.engine.media

import android.content.Context
import com.lomo.data.testing.DataFunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.io.File

class MediaStageRootProviderTest : DataFunSpec() {
    init {
        test("given a Direct workspace when staging media then its journal lives in private files") {
            val files = kotlin.io.path.createTempDirectory("stage-private").toFile()
            val documents = kotlin.io.path.createTempDirectory("stage-documents").toFile()
            try {
                val context = mockk<Context>()
                every { context.filesDir } returns files
                val provider = WorkspaceMediaStageRootProvider(context)
                provider.requireRoot() shouldBe File(files, HOST_MEDIA_STAGE_ROOT_NAME).absolutePath
                File(provider.requireRoot()).isDirectory shouldBe true
            } finally {
                files.deleteRecursively()
                documents.deleteRecursively()
            }
        }
    }
}
