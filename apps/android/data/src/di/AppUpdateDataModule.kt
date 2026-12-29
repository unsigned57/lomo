package com.lomo.data.di

import com.lomo.data.repository.AppRuntimeInfoRepositoryImpl
import com.lomo.data.repository.AppUpdateApkDownloader
import com.lomo.data.repository.AppUpdateApkVerifier
import com.lomo.data.repository.AppUpdateDownloadRepositoryImpl
import com.lomo.data.repository.AppUpdateHttpClientProvider
import com.lomo.data.repository.AppUpdateInstallAttemptStore
import com.lomo.data.repository.AppUpdateInstallerLauncher
import com.lomo.data.repository.AppUpdateInstallerResultObserver
import com.lomo.data.repository.AppUpdateRepositoryImpl
import com.lomo.data.repository.AppUpdateTransportOwner
import com.lomo.data.repository.FileProviderAppUpdateInstallerLauncher
import com.lomo.data.repository.JsonFileAppUpdateInstallAttemptStore
import com.lomo.data.repository.PackageManagerAppUpdateApkVerifier
import com.lomo.data.resources.ApkDataAndroidResources
import com.lomo.data.resources.DataAndroidResources
import com.lomo.domain.repository.AppRuntimeInfoRepository
import com.lomo.domain.repository.AppUpdateDownloadRepository
import com.lomo.domain.repository.AppUpdateRepository
import com.lomo.domain.repository.AppUpdateTransportLifecycleRepository
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.module
import java.io.File

val appUpdateDataModule = module {
    singleOf(::AppUpdateRepositoryImpl) bind AppUpdateRepository::class
    single {
        AppUpdateDownloadRepositoryImpl(
            context = androidContext(),
            resources = get(),
            downloader = get(),
            apkVerifier = get(),
            installerResultObserver = get(),
            attemptStore = get(),
            installerLauncher = get(),
            dispatcherProvider = get(),
            applicationScope = get(named("ApplicationScope")),
        )
    } bind AppUpdateDownloadRepository::class
    singleOf(::AppRuntimeInfoRepositoryImpl) bind AppRuntimeInfoRepository::class

    single<DataAndroidResources> { ApkDataAndroidResources(androidContext()) }
    single<AppUpdateInstallAttemptStore> {
        JsonFileAppUpdateInstallAttemptStore(File(androidContext().filesDir, "update-install/attempt.json"))
    }
    single<AppUpdateInstallerLauncher> { FileProviderAppUpdateInstallerLauncher(androidContext(), get()) }

    single { AppUpdateTransportOwner.createDefault() }
    single<AppUpdateHttpClientProvider> { get<AppUpdateTransportOwner>() }
    single<AppUpdateApkDownloader> { get<AppUpdateTransportOwner>().createDownloader() }
    single<AppUpdateTransportLifecycleRepository> { get<AppUpdateTransportOwner>() }

    single { PackageManagerAppUpdateApkVerifier(androidContext(), get()) }
    single<AppUpdateApkVerifier> { get<PackageManagerAppUpdateApkVerifier>() }
    single<AppUpdateInstallerResultObserver> { get<PackageManagerAppUpdateApkVerifier>() }
}
