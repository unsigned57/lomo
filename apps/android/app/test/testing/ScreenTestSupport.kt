package com.lomo.app.testing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.paging.PagingData
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope

internal inline fun <reified T : ViewModel> TestScope.screen(crossinline create: () -> T): T {
    val store = ViewModelStore()
    val provider = ViewModelProvider.create(store, viewModelFactory { initializer { create() } })
    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            store.clear()
        }
    }
    return provider[T::class]
}

internal fun <T : Any> TestScope.present(
    pages: Flow<PagingData<T>>,
    dispatcher: CoroutineDispatcher,
): PagingDataPresenter<T> {
    val presenter = object : PagingDataPresenter<T>(dispatcher) {
        override suspend fun presentPagingDataEvent(event: PagingDataEvent<T>) = Unit
    }
    backgroundScope.launch { pages.collectLatest(presenter::collectFrom) }
    return presenter
}
