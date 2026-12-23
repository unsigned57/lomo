package com.lomo.app.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import androidx.paging.compose.collectAsLazyPagingItems
import com.lomo.app.feature.gallery.GalleryReelMode
import com.lomo.app.feature.gallery.GalleryReelScreen
import com.lomo.app.feature.gallery.GalleryUiItem
import com.lomo.app.feature.main.MainViewModel
import com.lomo.app.feature.memo.MemoMenuBinder
import com.lomo.app.feature.memo.MemoMenuContextAction
import com.lomo.app.feature.memo.memoMenuPreferences
import com.lomo.app.feature.memo.rememberMemoMenuCommandHandler
import com.lomo.app.util.activityKoinViewModel
import org.koin.compose.koinInject

internal fun NavGraphBuilder.addGalleryReelDestination(
    transitions: NavigationTransitions,
    navController: NavHostController,
    popBackStackSafely: () -> Unit,
    navigateToShare: (String, Long) -> Unit,
    lanShareEnabled: Boolean,
) {
    composable<NavRoute.GalleryReel>(
        enterTransition = transitions.imageViewerEnter,
        exitTransition = transitions.imageViewerExit,
        popEnterTransition = transitions.imageViewerPopEnter,
        popExitTransition = transitions.imageViewerPopExit,
    ) { entry ->
        val route = entry.toRoute<NavRoute.GalleryReel>()
        val mainViewModel: MainViewModel = activityKoinViewModel()
        val appPreferences by mainViewModel.appPreferences.collectAsStateWithLifecycle()
        val viewers = koinInject<ViewerRoutes>()
        val selection = remember(viewers, route) { viewers.selection(route) }
        if (selection == null) {
            androidx.compose.runtime.LaunchedEffect(route.payloadKey) {
                popBackStackSafely()
            }
            return@composable
        }

        val launchMemoId = selection.memoId
        val reelScope = rememberCoroutineScope()
        val reelPages = remember(mainViewModel, reelScope, launchMemoId) {
            mainViewModel.galleryReelPagedUiItems(launchMemoId, reelScope)
        }
        val galleryItems = reelPages.collectAsLazyPagingItems()
        val liveGalleryItems = galleryItems.itemSnapshotList.items
        val request = remember(selection, liveGalleryItems) { selection.request(liveGalleryItems) }
            ?: return@composable

        var activeMemoId by rememberSaveable(route.payloadKey) {
            mutableStateOf(request.entries.getOrNull(request.initialMemoIndex)?.memoId.orEmpty())
        }
        val activeMemoDetail = collectGalleryMemoDetail(mainViewModel, activeMemoId)

        CompositionLocalProvider(
            com.lomo.ui.util.LocalAnimatedVisibilityScope provides this,
        ) {
            val memoMenuCommandHandler =
                rememberMemoMenuCommandHandler(
                    presentationState = appPreferences.memoMenuPreferences(),
                    onEditMemo = { memoId ->
                        mainViewModel.requestOpenMemo(memoId)
                        navController.popBackStackToMainOrNavigate()
                    },
                    onDeleteMemo = mainViewModel.deleteMemo,
                    onLanShare = navigateToShare.takeIf { lanShareEnabled },
                    contextAction = MemoMenuContextAction.Jump(mainViewModel.requestFocusMemoInDefaultMainList) {
                        navController.popBackStackToMainOrNavigate()
                    },
                    onVersionHistory = { selection -> mainViewModel.loadVersionHistory(selection.memo) },
                )

            MemoMenuBinder(
                commandHandler = memoMenuCommandHandler,
            ) { showMenu ->
                GalleryReelScreen(
                    onTagClick = { tag -> navController.navigate(NavRoute.Tag(tag)) },
                    request = request,
                    viewerMode = GalleryReelMode.Gallery,
                    activeMemoDetail = activeMemoDetail,
                    onActiveMemoIdChanged = { memoId -> activeMemoId = memoId },
                    onMemoAccess = { memoId -> accessGalleryMemo(galleryItems, memoId) },
                    onBackClick = popBackStackSafely,
                    onTodoClick = mainViewModel.updateMemo,
                    onShowMenu = showMenu,
                )
            }
            com.lomo.app.feature.main.MainVersionHistoryEffectHost(
                bindings = mainViewModel.versionHistoryEffectBindings,
            )
        }
    }
}

@Composable
private fun collectGalleryMemoDetail(viewModel: MainViewModel, memoId: String): com.lomo.app.feature.main.MemoUiModel? {
    val details = remember(viewModel, memoId) {
        memoId.takeIf(String::isNotBlank)?.let(viewModel.observeMemoUiModel)
            ?: kotlinx.coroutines.flow.flowOf(null)
    }
    return details.collectAsStateWithLifecycle(initialValue = null).value
}

private fun accessGalleryMemo(items: androidx.paging.compose.LazyPagingItems<GalleryUiItem>, memoId: String) {
    val index = items.itemSnapshotList.items.indexOfFirst { it.memoId == memoId }
    if (index >= 0) items[index]
}

private fun NavHostController.popBackStackToMainOrNavigate() {
    if (!popBackStack(NavRoute.Main, inclusive = false)) {
        navigate(NavRoute.Main) {
            launchSingleTop = true
        }
    }
}
