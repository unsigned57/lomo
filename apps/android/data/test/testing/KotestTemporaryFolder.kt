package com.lomo.data.testing

import java.io.File
import kotlin.io.path.createTempDirectory

class KotestTemporaryFolder {
    val root: File = createTempDirectory("lomo-data-").toFile()

    fun newFolder(path: String, vararg additionalPathSegments: String): File = listOf(path, *additionalPathSegments)
        .fold(root) { parent, child -> parent.resolve(child) }
        .apply { mkdirs() }

    fun newFile(name: String): File = root.resolve(name).apply {
        parentFile?.mkdirs()
        createNewFile()
    }

    fun cleanup() {
        root.deleteRecursively()
    }
}
