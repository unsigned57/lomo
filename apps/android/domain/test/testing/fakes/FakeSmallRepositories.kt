package com.lomo.domain.testing.fakes

import com.lomo.domain.model.AppUpdateFetchException
import com.lomo.domain.model.AppUpdateFetchFailure
import com.lomo.domain.model.AppUpdateInfo
import com.lomo.domain.model.LatestAppRelease
import com.lomo.domain.repository.AppRuntimeInfoRepository
import com.lomo.domain.repository.AppUpdateRepository
import com.lomo.domain.repository.AppVersionRepository

class FakeAppUpdateRepository(
    var latestRelease: LatestAppRelease? = null,
    var fetchFailure: AppUpdateFetchFailure? = null,
) : AppUpdateRepository {
    var fetchLatestReleaseCallCount = 0
        private set

    override suspend fun fetchLatestRelease(): LatestAppRelease {
        fetchLatestReleaseCallCount += 1
        fetchFailure?.let { throw AppUpdateFetchException(it) }
        return latestRelease
            ?: throw AppUpdateFetchException(
                AppUpdateFetchFailure.MalformedResponse("test fixture: no latest release"),
            )
    }
}

class FakeAppRuntimeInfoRepository(var currentVersionName: String = "1.0.0", var currentVersionCode: Long? = null) :
    AppRuntimeInfoRepository {
    var getCurrentVersionNameCallCount = 0
        private set
    var getCurrentVersionCodeCallCount = 0
        private set

    override suspend fun getCurrentVersionName(): String {
        getCurrentVersionNameCallCount += 1
        return currentVersionName
    }

    override suspend fun getCurrentVersionCode(): Long? {
        getCurrentVersionCodeCallCount += 1
        return currentVersionCode
    }
}

class FakeAppVersionRepository(var lastAppVersion: String? = null) : AppVersionRepository {
    val updatedVersions = mutableListOf<String?>()

    override suspend fun getLastAppVersionOnce(): String? = lastAppVersion

    override suspend fun updateLastAppVersion(version: String?) {
        updatedVersions += version
        lastAppVersion = version
    }
}

fun AppUpdateInfo?.versionOrNull(): String? = this?.version
