package com.lomo.data.source

import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.testing.fakes.FakeAttachmentNameClassifier
import com.lomo.domain.usecase.DispatcherProvider
import io.mockk.mockk

internal suspend fun MediaStorageSelection.images(
    classifier: AttachmentNameClassifier = FakeAttachmentNameClassifier(),
    documents: PlatformDocumentsGateway = mockk(),
): List<Pair<String, String>> = buildList {
    FileMediaStorageDataSource(documents, DispatcherProvider.Default, classifier)
        .visitImageFiles(this@images) { path, location -> add(path to location) }
}
