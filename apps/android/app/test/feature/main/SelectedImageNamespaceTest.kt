package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.io.path.createTempDirectory

class SelectedImageNamespaceTest : AppFunSpec() {
    init {
        test("given opaque SAF documents when rendered then only observed provider locations are used") {
            val old = "content://provider/document/opaque-old"
            val fresh = "content://provider/document/opaque-new"
            MemoUiImageContentResolver().resolveProjectedImageUrls(
                listOf("media/old.png", "images/new.png", "images/missing.png"),
                "content://provider/tree/notes",
                "content://provider/tree/pictures",
                MediaLocations(mapOf("media/old.png" to old, "images/new.png" to fresh)),
            ) shouldBe listOf(old, fresh, "images/missing.png")
        }

        test("a dedicated image directory owns qualified paths even when the same files exist in notes") {
            val workspace = createTempDirectory("lomo-notes-").toFile()
            val selected = createTempDirectory("lomo-images-").toFile()
            try {
                val paths = listOf("media/photo.png", "image/older.png", "nested/photo.png")
                for (path in paths) {
                    for (root in listOf(workspace, selected)) {
                        root.resolve(path).apply {
                            requireNotNull(parentFile).mkdirs()
                            writeText(root.name)
                        }
                    }
                }
                MemoUiImageContentResolver().resolveProjectedImageUrls(
                    paths,
                    workspace.path,
                    selected.path,
                    MediaLocations(),
                ) shouldBe paths.map { selected.resolve(it).path }
            } finally {
                workspace.deleteRecursively()
                selected.deleteRecursively()
            }
        }

        test("a shared root needs the observed image location and never guesses from a filename") {
            val workspace = createTempDirectory("lomo-shared-").toFile()
            try {
                val image = workspace.resolve("images/a.png").apply {
                    requireNotNull(parentFile).mkdirs()
                    writeText("image")
                }
                workspace.resolve("a.png").writeText("wrong file")
                val observed = image.toURI().toString()
                val resolver = MemoUiImageContentResolver()
                fun resolve(locations: MediaLocations) = resolver.resolveProjectedImageUrls(
                    listOf("images/a.png"),
                    workspace.path,
                    workspace.path,
                    locations,
                ).single()
                resolve(MediaLocations()) shouldBe "images/a.png"
                resolve(MediaLocations(mapOf("images/a.png" to observed))) shouldBe image.toURI().toString()
            } finally {
                workspace.deleteRecursively()
            }
        }

        test(
            "given a selected SAF child when rendered then observed provider IDs answer and missing paths stay unresolved",
        ) {
            val base = "content://provider/tree/parent/document/parent%2Fimages"
            val selected = "content://provider/document/opaque-selected-photo"
            val resolver = MemoUiImageContentResolver()
            resolver.resolveProjectedImageUrls(
                listOf("images/photo.png"),
                null,
                base,
                MediaLocations(mapOf("images/photo.png" to selected)),
            ).single() shouldBe selected
            resolver.resolveProjectedImageUrls(
                listOf("images/missing.png"),
                null,
                base,
                MediaLocations(),
            ).single() shouldBe "images/missing.png"
        }
        test(
            "given selected images when resolving qualified paths then display follows the mount across switches and misses",
        ) {
            val workspace = createTempDirectory("lomo-image-workspace").toFile()
            val selected = createTempDirectory("lomo-image-selected").toFile()
            val next = createTempDirectory("lomo-image-next").toFile()
            try {
                val resolver = MemoUiImageContentResolver()
                for (name in listOf("photo.png", "nested/photo.png")) {
                    File(workspace, "images/$name").apply {
                        requireNotNull(parentFile).mkdirs()
                        writeText("old")
                    }
                    File(selected, name).apply {
                        requireNotNull(parentFile).mkdirs()
                        writeText("selected")
                    }
                    fun resolve(root: File) = resolver.resolveProjectedImageUrls(
                        listOf("images/$name"),
                        workspace.path,
                        root.path,
                        MediaLocations(),
                    ).single()
                    resolve(selected) shouldBe File(selected, name).path
                    resolve(next) shouldBe File(next, name).path
                }
            } finally {
                workspace.deleteRecursively()
                selected.deleteRecursively()
                next.deleteRecursively()
            }
        }
    }
}
