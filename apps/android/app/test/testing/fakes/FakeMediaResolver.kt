package com.lomo.app.provider

import com.lomo.app.testing.fakes.FakeMediaRepository
import kotlinx.coroutines.flow.StateFlow

class FakeMediaResolver(repository: FakeMediaRepository, private val overrideFlow: StateFlow<MediaLocations>? = null) :
    MediaResolver(repository) {
    override val imageMap: StateFlow<MediaLocations>
        get() = overrideFlow ?: super.imageMap
}
