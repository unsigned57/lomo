package com.lomo.app.feature.search

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import com.lomo.app.feature.common.EditableMemoCollection
import com.lomo.app.feature.image.ImageViewerRequest
import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.feature.memo.MemoEditorSessionState
import com.lomo.app.feature.memo.MemoMenuContextAction
import com.lomo.app.feature.memo.existingMemoEditorSurface
import com.lomo.app.feature.memo.memoMenuPreferences
import com.lomo.app.feature.memo.rememberFullMemoEditorOpener
import com.lomo.app.feature.memo.rememberMemoEditorController
import com.lomo.app.feature.memo.rememberMemoMenuCommandHandler
import com.lomo.app.util.injectedKoinViewModel

/**
 * Material 3 Expressive full-screen search surface. Collects the search state, hoists the ViewModel
 * commands once, and closes the keyboard before leaving the page.
 */
@Composable
fun SearchScreen(
    onBackClick: () -> Unit,
    onNavigateToImage: (ImageViewerRequest) -> Unit,
    onNavigateToShare: (String, Long) -> Unit = { _, _ -> },
    onRequestFocusMemo: (String) -> Unit = {},
    onNavigateToMain: () -> Unit = onBackClick,
    lanShareEnabled: Boolean = true,
    viewModel: SearchViewModel = injectedKoinViewModel(),
) {
    val pagedItems = viewModel.pagedUiMemos.collectAsLazyPagingItems()
    val collection = viewModel.collection
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val uiState = collectSearchScreenUiSnapshot(state, collection, pagedItems)
    val inputState = rememberTextFieldState(initialText = uiState.query)
    val inputScroll = rememberScrollState()
    LaunchedEffect(uiState.query) {
        if (inputState.text.toString() != uiState.query) {
            inputState.edit { replace(0, length, uiState.query) }
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val searchResultListState = rememberLazyListState()
    val editorController = rememberMemoEditorController()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val collapseSearch: () -> Unit = {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onBackClick()
    }

    SearchBarSnackbarEffect(
        errorMessage = uiState.errorMessage,
        snackbarHostState = snackbarHostState,
        onClearError = collection.actions::clearError,
    )

    val mainViewModel: com.lomo.app.feature.main.MainViewModel = com.lomo.app.util.activityKoinViewModel()
    val memoMenuCommandHandler =
        rememberMemoMenuCommandHandler(
            presentationState = uiState.menuPreferences,
            onEditMemo = rememberFullMemoEditorOpener(editorController, collection::reportError),
            onDeleteMemo = collection::deleteMemo,
            onLanShare = onNavigateToShare.takeIf { lanShareEnabled },
            contextAction = MemoMenuContextAction.Jump(onRequestFocusMemo, onNavigateToMain),
            onVersionHistory = { selection -> mainViewModel.loadVersionHistory(selection.memo) },
        )
    val editorSurface =
        existingMemoEditorSurface(
            session =
            MemoEditorSessionState(
                imageDirectory = uiState.imageDirectory,
                ownerDraftId = collection.ownerDraftId,
                rootPath = uiState.rootDirectory,
                imageMap = uiState.imageMap,
            ),
            toolbarToolOrder = uiState.inputToolbarToolOrder,
            onUpdateMemo = collection::submitMemoUpdate,
            submissionState = collection.editorSubmissionState,
            onSaveImages = collection::saveImages,
            onToolbarOrderChanged = collection.updateInputToolbarToolOrder,
        )

    SearchBars(
        inputState = inputState,
        inputScroll = inputScroll,
        onNavigateToImage = onNavigateToImage,
        uiState = uiState,
        pagedItems = pagedItems,
        memoMenuCommandHandler = memoMenuCommandHandler,
        editorController = editorController,
        editorSurface = editorSurface,
        snackbarHostState = snackbarHostState,
        searchResultListState = searchResultListState,
        onCollapse = collapseSearch,
        commands = viewModel.screenCommands,
    )
}

@Composable
private fun collectSearchScreenUiSnapshot(
    state: SearchScreenState,
    collection: EditableMemoCollection,
    pagedItems: LazyPagingItems<MemoUiModel>,
): SearchScreenUiSnapshot {
    val appPreferences by collection.appPreferences.collectAsStateWithLifecycle()
    val rootDirectory by collection.rootDirectory.collectAsStateWithLifecycle()
    val imageDirectory by collection.imageDirectory.collectAsStateWithLifecycle()
    val imageMap by collection.imageMap.collectAsStateWithLifecycle()
    val errorMessage by collection.actions.errorMessage.collectAsStateWithLifecycle()

    val showLoading = state.isSearching || pagedItems.loadState.refresh is LoadState.Loading

    return SearchScreenUiSnapshot(
        query = state.query,
        activeQuery = state.activeQuery,
        searchMode = state.searchMode,
        showLoading = showLoading,
        searchFilter = state.filter,
        menuPreferences = appPreferences.memoMenuPreferences(),
        doubleTapEditEnabled = appPreferences.doubleTapEditEnabled,
        freeTextCopyEnabled = appPreferences.freeTextCopyEnabled,
        inputToolbarToolOrder = appPreferences.inputToolbarToolOrder,
        rootDirectory = rootDirectory,
        imageDirectory = imageDirectory,
        imageMap = imageMap,
        errorMessage = errorMessage,
    )
}

@Composable
private fun SearchBarSnackbarEffect(
    errorMessage: String?,
    snackbarHostState: SnackbarHostState,
    onClearError: () -> Unit,
) {
    LaunchedEffect(errorMessage) {
        errorMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            onClearError()
        }
    }
}
