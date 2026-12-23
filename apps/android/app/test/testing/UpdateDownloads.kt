package com.lomo.app.testing

import com.lomo.app.feature.update.AppUpdateDownloadManager
import com.lomo.app.testing.fakes.FakeAppUpdateDownloadRepository
import com.lomo.domain.repository.AppUpdateDownloadRepository
import kotlinx.coroutines.CoroutineScope

internal fun CoroutineScope.updateDownloads(
    repository: AppUpdateDownloadRepository = FakeAppUpdateDownloadRepository(),
) = AppUpdateDownloadManager(repository, this) { "Download failed" }
