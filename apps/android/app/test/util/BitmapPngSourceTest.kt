package com.lomo.app.util

import android.graphics.Bitmap
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.usecase.PersistShareImageUseCase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream

class BitmapPngSourceTest : AppFunSpec() {
    init {
        test("Android refusing to encode a bitmap fails the share before a path is published") {
            val bitmap = mockk<Bitmap>()
            every { bitmap.compress(any(), any(), any()) } returns false
            every { bitmap.recycle() } returns Unit
            val save = PersistShareImageUseCase { _, write ->
                write(ByteArrayOutputStream())
                "unusable.png"
            }

            shouldThrow<IllegalStateException> {
                save.memo(BitmapPngSource(bitmap))
            }.message shouldBe "Failed to encode share image as PNG"
        }
    }
}
