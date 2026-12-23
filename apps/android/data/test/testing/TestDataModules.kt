package com.lomo.data.testing

import android.app.AlarmManager
import android.content.ContentResolver
import android.content.Context
import com.lomo.data.di.dataModules
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.testing.fakes.memoryCredentials
import com.lomo.domain.model.WorkspaceProcessDuty
import com.lomo.domain.repository.CredentialRepository
import com.lomo.domain.usecase.DispatcherProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.io.path.createTempDirectory

internal suspend fun TestScope.withDataModules(
    overrides: Module? = null,
    store: LomoDataStore = testLomoDataStore(backgroundScope),
    block: suspend Koin.() -> Unit,
) {
    val directory = createTempDirectory("lomo test #").toFile()
    val resolver = mockk<ContentResolver>()
    every { resolver.persistedUriPermissions } returns emptyList()
    val host = mockk<Context>()
    every { host.filesDir } returns directory
    every { host.cacheDir } returns directory
    every { host.noBackupFilesDir } returns directory
    every { host.contentResolver } returns resolver
    every { host.getSystemService(Context.ALARM_SERVICE) } returns mockk<AlarmManager>()
    val app = koinApplication(createEagerInstances = false) {
        modules(dataModules)
        modules(
            module {
                single<Context> { host }
                single { DispatcherProvider.Default }
                single<CoroutineScope>(named("ApplicationScope")) { backgroundScope }
                single<LomoDataStore> { store }
                single { memoryCredentials() } bind CredentialRepository::class
                single { WorkspaceProcessDuty.OWNED }
            },
        )
        overrides?.let { modules(it) }
    }
    try {
        app.koin.block()
    } finally {
        app.close()
        directory.deleteRecursively()
    }
}
