package com.lomo.data.repository

import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.testLomoDataStore
import com.lomo.domain.model.MediaDirectoryChange
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceRootTransitionCorruptionException
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.io.path.createTempFile

class DirectorySettingsTest : DataFunSpec() {
    init {
        val root = StorageLocation("/workspace")
        val next = StorageLocation("content://provider/tree/next")
        for (activated in listOf(false, true)) {
            test("reopening after a crash before commit restores only the old root (activated=$activated)") {
                runTest {
                    val file = createTempFile("lomo-recovery", ".preferences_pb").toFile().apply { deleteOnExit() }
                    val writer = Job(backgroundScope.coroutineContext[Job])
                    val firstScope = CoroutineScope(backgroundScope.coroutineContext + writer)
                    fun open(scope: CoroutineScope): DirectorySettingsRepository = directories(
                        LomoDataStore(PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })),
                    )
                    val initial = open(firstScope)
                    initial.applyLocation(StorageAreaUpdate(StorageArea.ROOT, root))
                    val prepared = initial.prepareRootTransition(next, null)
                    if (activated) initial.markRootTransitionActivated(prepared.id)
                    initial.currentRootLocation() shouldBe root
                    writer.cancelAndJoin()

                    val reopened = open(backgroundScope)
                    reopened.recoverRootLocation() shouldBe root
                    reopened.currentRootLocation() shouldBe root
                    reopened.pendingRootTransition() shouldBe null
                }
            }
        }

        test("a new root becomes visible only after activation and commit") {
            runTest {
                val settings = directories(testLomoDataStore(backgroundScope))
                settings.applyLocation(StorageAreaUpdate(StorageArea.ROOT, root))
                val pending = settings.prepareRootTransition(next, null)
                shouldThrow<WorkspaceRootTransitionCorruptionException> { settings.commitRootTransition(pending.id) }
                settings.pendingRootTransition() shouldBe pending
                settings.markRootTransitionActivated(pending.id)
                settings.currentRootLocation() shouldBe root
                settings.commitRootTransition(pending.id)
                settings.currentRootLocation() shouldBe next
                settings.pendingRootTransition() shouldBe null
            }
        }

        for (area in listOf(StorageArea.IMAGE, StorageArea.VOICE)) {
            test("$area rebinding, recovery and clearing retain the other media selection") {
                runTest {
                    val settings = directories(testLomoDataStore(backgroundScope))
                    settings.applyLocation(StorageAreaUpdate(StorageArea.ROOT, root))
                    val other = if (area == StorageArea.IMAGE) StorageArea.VOICE else StorageArea.IMAGE
                    val untouched = StorageLocation("/unchanged")
                    settings.applyLocation(StorageAreaUpdate(other, untouched))
                    val initial = MediaDirectoryChange(area, null, next)
                    val interrupted = settings.prepareRootTransition(root, initial)
                    settings.markRootTransitionActivated(interrupted.id)
                    settings.recoverRootLocation() shouldBe root
                    settings.currentLocation(area) shouldBe null
                    settings.pendingRootTransition() shouldBe null

                    for (change in listOf(initial, MediaDirectoryChange(area, next, null))) {
                        val transition = settings.prepareRootTransition(root, change)
                        settings.pendingRootTransition()?.mediaChange shouldBe change
                        settings.currentLocation(area) shouldBe change.previous
                        settings.markRootTransitionActivated(transition.id)
                        settings.currentLocation(area) shouldBe change.previous
                        settings.commitRootTransition(transition.id)
                        settings.currentLocation(area) shouldBe change.candidate
                        settings.currentRootLocation() shouldBe root
                        settings.currentLocation(other) shouldBe untouched
                        settings.pendingRootTransition() shouldBe null
                    }
                }
            }
        }

        test("a stale media transition cannot overwrite a newer selection") {
            runTest {
                val settings = directories(testLomoDataStore(backgroundScope))
                settings.applyLocation(StorageAreaUpdate(StorageArea.ROOT, root))
                val old = StorageLocation("/old-images")
                val external = StorageLocation("/external-images")
                settings.applyLocation(StorageAreaUpdate(StorageArea.IMAGE, old))
                val pending = settings.prepareRootTransition(root, MediaDirectoryChange(StorageArea.IMAGE, old, next))
                settings.applyLocation(StorageAreaUpdate(StorageArea.IMAGE, external))
                shouldThrow<WorkspaceRootTransitionCorruptionException> {
                    settings.markRootTransitionActivated(
                        pending.id,
                    )
                }
                settings.currentLocation(StorageArea.IMAGE) shouldBe external
            }
        }

        test("pruning unused grants protects pending, shared, cross-user and installed locations") {
            runTest {
                val grants = PersistedGrantHarness()
                val store = testLomoDataStore(backgroundScope)
                val settings = directories(store, grants.context)
                val notes = StorageLocation("content://0@provider/tree/notes")
                val old = StorageLocation("content://provider/tree/old")
                val inbox = StorageLocation("content://provider/tree/inbox")
                val shared = "content://provider/tree/shared"
                settings.applyLocation(StorageAreaUpdate(StorageArea.ROOT, notes))
                settings.applyLocation(StorageAreaUpdate(StorageArea.IMAGE, old))
                store.updateS3LocalSyncDirectory(shared)
                val transition = settings.prepareRootTransition(
                    notes,
                    MediaDirectoryChange(StorageArea.IMAGE, old, next),
                )
                val needed = setOf("content://provider/tree/notes", old.raw, next.raw, inbox.raw, shared)
                grants.grant(needed + "content://provider/tree/orphan")
                settings.applyLocation(StorageAreaUpdate(StorageArea.SYNC_INBOX, inbox))
                grants.remaining() shouldBe needed
                settings.currentLocation(StorageArea.IMAGE) shouldBe old
                settings.rollbackRootTransition(transition.id)

                val pending = settings.prepareRootTransition(next, null)
                settings.applyLocation(StorageAreaUpdate(StorageArea.VOICE, inbox))
                grants.remaining() shouldBe needed
                settings.markRootTransitionActivated(pending.id)
                settings.commitRootTransition(pending.id)
                settings.currentRootLocation() shouldBe next
            }
        }

        test("failed access to grants leaves the committed root untouched") {
            runTest {
                val grants = PersistedGrantHarness()
                val settings = directories(testLomoDataStore(backgroundScope), grants.context)
                settings.applyLocation(StorageAreaUpdate(StorageArea.ROOT, root))
                every { grants.resolver.persistedUriPermissions } throws SecurityException("provider failed")
                shouldThrow<SecurityException> { settings.applyLocation(StorageAreaUpdate(StorageArea.ROOT, next)) }
                settings.currentRootLocation() shouldBe root
            }
        }
    }

    private fun directories(
        store: LomoDataStore,
        context: Context = PersistedGrantHarness().context,
    ): DirectorySettingsRepository = DirectorySettingsRepositoryImpl(context, store, DispatcherProvider.Default)
}

private class PersistedGrantHarness {
    val context = mockk<Context>()
    val resolver = mockk<ContentResolver>()
    private var permissions = emptyList<UriPermission>()

    fun grant(locations: Set<String>) {
        permissions = locations.map { location ->
            val grant = mockk<Uri>()
            every { grant.toString() } returns location
            mockk<UriPermission> { every { uri } returns grant }
        }
    }

    fun remaining(): Set<String> = permissions.map { it.uri.toString() }.toSet()

    init {
        every { context.contentResolver } returns resolver
        every { resolver.persistedUriPermissions } answers { permissions }
        every { resolver.releasePersistableUriPermission(any(), any()) } answers {
            val released = firstArg<Uri>()
            permissions = permissions.filterNot { it.uri == released }
        }
    }
}
