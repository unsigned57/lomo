package com.lomo.data.testing

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.lomo.data.local.datastore.LomoDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import java.io.InterruptedIOException
import kotlin.io.path.createTempFile

internal fun testPreferences(scope: CoroutineScope): DataStore<Preferences> {
    val file = createTempFile("lomo-", ".preferences_pb").toFile().apply { deleteOnExit() }
    return PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
}

internal fun testLomoDataStore(scope: CoroutineScope): LomoDataStore = LomoDataStore(testPreferences(scope))

/** Another commit becomes visible between readers. A reader still sees a complete settings revision. */
internal fun TestScope.switchingPreferences(before: Preferences, after: Preferences): DataStore<Preferences> =
    object : DataStore<Preferences> by testPreferences(backgroundScope) {
        private var committed = before
        override val data = flow {
            val visible = committed
            committed = after
            emit(visible)
        }
    }

internal fun DataStore<Preferences>.interruptAfterCommit(): DataStore<Preferences> =
    object : DataStore<Preferences> by this {
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            this@interruptAfterCommit.updateData(transform)
            throw InterruptedIOException("interrupted after commit")
        }
    }
