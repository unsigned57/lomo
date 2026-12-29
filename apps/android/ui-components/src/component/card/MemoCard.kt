package com.lomo.ui.component.card

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lomo.domain.model.ReminderMarker
import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.model.markdown.MarkdownSourceSpan
import com.lomo.ui.benchmark.LocalBenchmarkAnchorConfig
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.common.lomoCompactInteractiveHeight
import com.lomo.ui.component.markdown.MarkdownIrPresentationPlan
import com.lomo.ui.component.markdown.MarkdownMediaPresentation
import com.lomo.ui.component.markdown.MarkdownMediaPresentationResolver
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.cd_collapse
import com.lomo.ui.generated.resources.cd_expand
import com.lomo.ui.generated.resources.cd_more_options
import com.lomo.ui.generated.resources.memo_card_pending
import com.lomo.ui.generated.resources.memo_pinned_badge
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import org.jetbrains.compose.resources.stringResource

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun MemoCard(
    content: String,
    processedContent: String,
    timestamp: Long,
    displayTimestamp: String,
    tags: ImmutableList<String>,
    renderDocument: MarkdownRenderDocument,
    collapsedSummary: String,
    modifier: Modifier = Modifier,
    menuButtonModifier: Modifier = Modifier,
    onClick: () -> Unit = {},
    presentationPlan: MarkdownIrPresentationPlan? = null,
    isPinned: Boolean = false,
    /** The engine published this memo as a pending create; its durable commit is still in flight. */
    isPending: Boolean = false,
    allowFreeTextCopy: Boolean = false,
    expandOnClick: Boolean = false,
    isExpanded: Boolean? = null,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    onMenuClick: (() -> Unit)? = null,
    onTagClick: (String) -> Unit = {},
    onTodoClick: ((MarkdownSourceSpan) -> Unit)? = null,
    onImageClick: ((String) -> Unit)? = null,
    shouldShowExpand: Boolean = false,
    reminders: ImmutableList<ReminderMarker> = persistentListOf(),
    onReminderClick: (ReminderMarker) -> Unit = {},
    menuContent: (@Composable () -> Unit)? = null,
    supplementaryPills: ImmutableList<MemoCardMetadataPill> = persistentListOf(),
    mediaPresentationResolver: MarkdownMediaPresentationResolver? = null,
    mediaContent: (@Composable (MarkdownMediaPresentation) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val collapsedHeightPx = remember(density) { with(density) { MemoCardTokens.CollapsedBodyMaxHeight.roundToPx() } }
    val hasVisualMedia =
        remember(renderDocument) {
            renderDocument.attachments.any {
                it.mediaClass == com.lomo.domain.model.MediaClass.IMAGE ||
                    it.mediaClass == com.lomo.domain.model.MediaClass.VIDEO
            }
        }
    val heightState =
        rememberMemoCardMeasuredHeight(
            content = content,
            processedContent = processedContent,
            renderDocument = renderDocument,
            presentationPlan = presentationPlan,
            density = density,
            collapsedHeightPx = collapsedHeightPx,
            skipOverflowTracking = shouldShowExpand || hasVisualMedia,
        )
    val canExpand =
        shouldShowMemoCardExpand(
            contentHeightPx = if (heightState.exceedsCollapsedHeight) collapsedHeightPx + 1 else 0,
            collapsedHeightPx = collapsedHeightPx,
            hasHiddenContent = shouldShowExpand,
            hasImages = hasVisualMedia,
        )
    val expansion =
        rememberMemoCardExpansion(
            timestamp = timestamp,
            hasImages = hasVisualMedia,
            isExpanded = isExpanded,
            shouldShowExpand = canExpand,
            processedContent = processedContent,
            collapsedSummary = collapsedSummary,
            onExpandedChange = onExpandedChange,
        )
    val clampBodyHeight = shouldClampMemoCardBody(
        requestedExpanded = expansion.requestedExpanded,
        hasImages = hasVisualMedia,
    )
    val haptic = com.lomo.ui.util.LocalAppHapticFeedback.current
    val cardInteractionSource = remember { MutableInteractionSource() }
    val tapSequence = rememberMemoCardTapSequence(isDoubleTapEnabled = onDoubleClick != null)
    val pointerHandlers =
        rememberMemoCardPointerHandlers(
            tapSequence = tapSequence,
            haptic = haptic,
            canExpand = canExpand,
            expandOnClick = expandOnClick,
            requestedExpanded = expansion.requestedExpanded,
            updateExpanded = expansion.updateExpanded,
            onClick = onClick,
            onDoubleClick = onDoubleClick,
            onMenuClick = onMenuClick,
        )
    MemoCardRenderedContent(
        supplementaryPills = supplementaryPills,
        cardInteractionSource = cardInteractionSource,
        displayTimestamp = displayTimestamp,
        isPinned = isPinned,
        isPending = isPending,
        allowFreeTextCopy = allowFreeTextCopy,
        haptic = haptic,
        onMenuClick = onMenuClick,
        menuContent = menuContent,
        processedContent = processedContent,
        collapsedSummary = collapsedSummary,
        canExpand = canExpand,
        clampBodyHeight = clampBodyHeight,
        expansion = expansion,
        pointerHandlers = pointerHandlers,
        onBodyHeightChanged = heightState.onBodyHeightChanged,
        renderDocument = renderDocument,
        presentationPlan = presentationPlan,
        onTodoClick = onTodoClick,
        onImageClick = onImageClick,
        mediaPresentationResolver = mediaPresentationResolver,
        mediaContent = mediaContent,
        tags = tags,
        reminders = reminders,
        onTagClick = onTagClick,
        onReminderClick = onReminderClick,
        modifier = modifier,
        menuButtonModifier = menuButtonModifier,
    )
}

@Composable
private fun MemoCardRenderedContent(
    supplementaryPills: ImmutableList<MemoCardMetadataPill>,
    cardInteractionSource: MutableInteractionSource,
    displayTimestamp: String,
    isPinned: Boolean,
    isPending: Boolean,
    allowFreeTextCopy: Boolean,
    haptic: com.lomo.ui.util.AppHapticFeedback,
    onMenuClick: (() -> Unit)?,
    menuContent: (@Composable () -> Unit)?,
    processedContent: String,
    collapsedSummary: String,
    canExpand: Boolean,
    clampBodyHeight: Boolean,
    expansion: MemoCardExpansion,
    pointerHandlers: MemoCardPointerHandlers,
    onBodyHeightChanged: (Int) -> Unit,
    renderDocument: MarkdownRenderDocument,
    presentationPlan: MarkdownIrPresentationPlan?,
    onTodoClick: ((MarkdownSourceSpan) -> Unit)?,
    onImageClick: ((String) -> Unit)?,
    mediaPresentationResolver: MarkdownMediaPresentationResolver?,
    mediaContent: (@Composable (MarkdownMediaPresentation) -> Unit)?,
    tags: ImmutableList<String>,
    reminders: ImmutableList<ReminderMarker>,
    onTagClick: (String) -> Unit,
    onReminderClick: (ReminderMarker) -> Unit,
    modifier: Modifier = Modifier,
    menuButtonModifier: Modifier = Modifier,
) {
    val interactionModifier =
        Modifier.rememberMemoCardInteractionModifier(
            allowFreeTextCopy = allowFreeTextCopy,
            cardInteractionSource = cardInteractionSource,
            onClick = pointerHandlers.effectiveOnClick,
            onLongClick = pointerHandlers.textLongClick,
        )
    val bodyState =
        rememberMemoCardBodyState(
            onBodyHeightChanged = onBodyHeightChanged,
            renderDocument = renderDocument,
            presentationPlan = presentationPlan,
            allowFreeTextCopy = allowFreeTextCopy,
            onBodyClick = pointerHandlers.effectiveOnClick,
            onLongClick = pointerHandlers.textLongClick,
            onTodoClick = onTodoClick,
            onImageClick = onImageClick,
            mediaPresentationResolver = mediaPresentationResolver,
            mediaContent = mediaContent,
        )

    MemoCardContainer(isPinned = isPinned, interactionSource = cardInteractionSource, modifier = modifier) {
        Column(modifier = interactionModifier.padding(MemoCardTokens.ContainerPadding)) {
            MemoCardHeader(
                displayTimestamp = displayTimestamp,
                isPinned = isPinned,
                isPending = isPending,
                onMenuClick = onMenuClick,
                haptic = haptic,
                modifier = menuButtonModifier,
                menuContent = menuContent,
            )
            Spacer(modifier = Modifier.height(MemoCardTokens.HeaderBottomSpacing))
            MemoCardBody(
                processedContent = processedContent,
                shouldShowExpand = canExpand,
                isCollapsedPreview = expansion.isCollapsedPreview,
                collapsedPreviewMode = expansion.collapsedPreviewMode,
                collapsedSummary = collapsedSummary,
                isExpanded = expansion.bodyExpanded,
                clampHeight = clampBodyHeight,
                animateSizeChanges = expansion.animatingExpansion,
                onAnimationFinished = expansion.onAnimationFinished,
                state = bodyState,
            )
            MemoCardFooter(
                tags = tags,
                reminders = reminders,
                supplementaryPills = supplementaryPills,
                shouldShowExpand = canExpand,
                isExpanded = expansion.requestedExpanded,
                haptic = haptic,
                onTagClick = onTagClick,
                onToggleExpanded = pointerHandlers.onToggleExpanded,
                onReminderClick = onReminderClick,
            )
        }
    }
}

@androidx.compose.runtime.Immutable
private data class MemoCardExpansion(
    val requestedExpanded: Boolean,
    val bodyExpanded: Boolean,
    val isCollapsedPreview: Boolean,
    val collapsedPreviewMode: MemoCardCollapsedPreviewMode,
    val animatingExpansion: Boolean,
    val onAnimationFinished: () -> Unit,
    val updateExpanded: (Boolean) -> Unit,
)

@Composable
private fun rememberMemoCardExpansion(
    timestamp: Long,
    hasImages: Boolean,
    isExpanded: Boolean?,
    shouldShowExpand: Boolean,
    processedContent: String,
    collapsedSummary: String,
    onExpandedChange: ((Boolean) -> Unit)?,
): MemoCardExpansion {
    var internalExpanded by rememberSaveable(timestamp) { mutableStateOf(false) }
    var animationTarget by remember(timestamp) { mutableStateOf<Boolean?>(null) }
    val requestedExpanded = isExpanded ?: internalExpanded
    val currentOnExpandedChange by rememberUpdatedState(onExpandedChange)
    val updateExpanded =
        remember(timestamp, isExpanded) {
            { expanded: Boolean ->
                animationTarget = expanded
                if (isExpanded == null) internalExpanded = expanded
                currentOnExpandedChange?.invoke(expanded)
                Unit
            }
        }
    val bodyExpanded = hasImages || !shouldShowExpand || requestedExpanded
    val isCollapsedPreview = !bodyExpanded
    return MemoCardExpansion(
        requestedExpanded = requestedExpanded,
        bodyExpanded = bodyExpanded,
        isCollapsedPreview = isCollapsedPreview,
        collapsedPreviewMode =
        resolveMemoCardCollapsedPreviewMode(
            isCollapsedPreview = isCollapsedPreview,
            hasProcessedContent = processedContent.isNotBlank(),
            collapsedSummary = collapsedSummary,
        ),
        animatingExpansion = animationTarget == requestedExpanded,
        onAnimationFinished = remember(timestamp) { { animationTarget = null } },
        updateExpanded = updateExpanded,
    )
}

@Composable
private fun MemoCardPendingBadge() {
    Surface(
        shape = MemoCardTokens.PinnedBadgeShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = stringResource(Res.string.memo_card_pending),
            style = MaterialTheme.typography.labelMedium,
            modifier =
            Modifier.padding(
                horizontal = MemoCardTokens.PinnedBadgeHorizontalPadding,
                vertical = MemoCardTokens.PinnedBadgeVerticalPadding,
            ),
        )
    }
}

private fun Modifier.rememberMemoCardInteractionModifier(
    allowFreeTextCopy: Boolean,
    cardInteractionSource: MutableInteractionSource,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
): Modifier = if (allowFreeTextCopy) {
    clip(MemoCardTokens.ContainerShape)
} else {
    this
        .clip(MemoCardTokens.ContainerShape)
        .combinedClickable(
            interactionSource = cardInteractionSource,
            indication = null,
            onClick = onClick,
            onLongClick = onLongClick,
        )
}

@Composable
private fun MemoCardHeader(
    displayTimestamp: String,
    isPinned: Boolean,
    isPending: Boolean,
    onMenuClick: (() -> Unit)?,
    haptic: com.lomo.ui.util.AppHapticFeedback,
    modifier: Modifier = Modifier,
    menuContent: (@Composable () -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = displayTimestamp,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (isPending) {
                Spacer(modifier = Modifier.width(AppSpacing.Small))
                MemoCardPendingBadge()
            }
        }
        MemoCardHeaderActions(
            isPinned = isPinned,
            onMenuClick = onMenuClick,
            haptic = haptic,
            modifier = modifier,
            menuContent = menuContent,
        )
    }
}

@Composable
private fun MemoCardHeaderActions(
    isPinned: Boolean,
    onMenuClick: (() -> Unit)?,
    haptic: com.lomo.ui.util.AppHapticFeedback,
    modifier: Modifier = Modifier,
    menuContent: (@Composable () -> Unit)?,
) {
    val componentMotion = LocalLomoMotion.current.component
    Row(
        horizontalArrangement = Arrangement.spacedBy(MemoCardTokens.HeaderActionSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        var everPinned by remember { mutableStateOf(isPinned) }
        if (isPinned && !everPinned) everPinned = true
        if (everPinned) {
            AnimatedVisibility(
                visible = isPinned,
                enter =
                fadeIn(componentMotion.fastEffectsSpec()) +
                    scaleIn(initialScale = 0.85f, animationSpec = componentMotion.fastSpatialSpec()),
                exit =
                fadeOut(componentMotion.fastEffectsSpec()) +
                    scaleOut(targetScale = 0.85f, animationSpec = componentMotion.fastSpatialSpec()),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = MemoCardTokens.PinnedBadgeShape,
                ) {
                    Row(
                        modifier =
                        Modifier.padding(
                            horizontal = MemoCardTokens.PinnedBadgeHorizontalPadding,
                            vertical = MemoCardTokens.PinnedBadgeVerticalPadding,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(MemoCardTokens.PinnedBadgeSpacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LomoIcon(
                            icon = LomoIcons.KeepFilled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(MemoCardTokens.PinnedIconSize),
                        )
                        Text(
                            text = stringResource(Res.string.memo_pinned_badge),
                            modifier = Modifier.benchmarkAnchor(LocalBenchmarkAnchorConfig.current.pinnedBadge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
            }
        }
        Box {
            if (onMenuClick != null) {
                val menuButtonSize = androidx.compose.ui.unit.DpSize(28.dp, 28.dp)
                LomoIconButton(
                    onClick = {
                        haptic.medium()
                        onMenuClick()
                    },
                    modifier =
                    Modifier
                        .lomoCompactInteractiveHeight(menuButtonSize.height)
                        .size(menuButtonSize)
                        .then(modifier),
                ) {
                    LomoIcon(
                        LomoIcons.MoreVert,
                        contentDescription = stringResource(Res.string.cd_more_options),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            menuContent?.invoke()
        }
    }
}

@Composable
private fun MemoCardBody(
    processedContent: String,
    shouldShowExpand: Boolean,
    isCollapsedPreview: Boolean,
    collapsedPreviewMode: MemoCardCollapsedPreviewMode,
    collapsedSummary: String,
    isExpanded: Boolean,
    clampHeight: Boolean,
    animateSizeChanges: Boolean,
    onAnimationFinished: () -> Unit,
    state: MemoCardBodyState,
) {
    val layoutMotion = LocalLomoMotion.current.layout
    val bodyTransitionMode = resolveMemoCardBodyTransitionMode(shouldShowExpand = shouldShowExpand)

    Box(
        modifier =
        Modifier
            .fillMaxWidth()
            .then(
                if (shouldShowExpand) {
                    // Keep the previous size for the first tap. Reflow and cache hydration snap.
                    Modifier.animateContentSize(
                        animationSpec = if (animateSizeChanges) layoutMotion.defaultSpatialSpec() else snap(),
                        finishedListener = { _, _ -> onAnimationFinished() },
                    )
                } else {
                    Modifier
                },
            )
            .heightIn(max = if (clampHeight) MemoCardTokens.CollapsedBodyMaxHeight else Dp.Infinity)
            .clipToBounds(),
    ) {
        MemoCardBodyContent(
            collapsedPreviewMode = collapsedPreviewMode,
            collapsedSummary = collapsedSummary,
            processedContent = processedContent,
            isExpanded = isExpanded,
            isCollapsedPreview = isCollapsedPreview,
            clampHeight = clampHeight,
            bodyTransitionMode = bodyTransitionMode,
            state = state,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoCardFooter(
    tags: ImmutableList<String>,
    reminders: ImmutableList<ReminderMarker>,
    supplementaryPills: ImmutableList<MemoCardMetadataPill>,
    shouldShowExpand: Boolean,
    isExpanded: Boolean,
    haptic: com.lomo.ui.util.AppHapticFeedback,
    onTagClick: (String) -> Unit,
    onToggleExpanded: () -> Unit,
    onReminderClick: (ReminderMarker) -> Unit,
) {
    val hasMetadataPills = tags.isNotEmpty() || reminders.isNotEmpty() || supplementaryPills.isNotEmpty()
    if (!shouldShowExpand && !hasMetadataPills) {
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = MemoCardTokens.FooterTopPadding),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.Small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasMetadataPills) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement =
                Arrangement.spacedBy(
                    space = MemoCardTokens.FooterItemSpacing,
                    alignment = Alignment.Start,
                ),
                verticalArrangement = Arrangement.spacedBy(MemoCardTokens.FooterItemSpacing),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                MemoCardTagPills(tags = tags, haptic = haptic, onTagClick = onTagClick)
                MemoCardReminderPills(
                    reminders = reminders,
                    haptic = haptic,
                    onReminderClick = onReminderClick,
                )
                MemoCardSupplementaryPills(pills = supplementaryPills, haptic = haptic)
            }
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }

        if (shouldShowExpand) {
            MemoCardExpandToggle(
                isExpanded = isExpanded,
                haptic = haptic,
                onToggleExpanded = onToggleExpanded,
            )
        }
    }
}

@Composable
private fun MemoCardExpandToggle(
    isExpanded: Boolean,
    haptic: com.lomo.ui.util.AppHapticFeedback,
    onToggleExpanded: () -> Unit,
) {
    val label = if (isExpanded) Res.string.cd_collapse else Res.string.cd_expand
    val chevronRotation by animateFloatAsState(
        targetValue = if (isExpanded) 180f else 0f,
        animationSpec = LocalLomoMotion.current.component.fastSpatialSpec(),
        label = "MemoCardExpandChevron",
    )
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MemoCardTokens.MetadataPillShape,
        modifier =
        Modifier
            .lomoCompactInteractiveHeight(MemoCardTokens.ExpandToggleVisualHeight)
            .clip(MemoCardTokens.MetadataPillShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = {
                    haptic.medium()
                    onToggleExpanded()
                },
            ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MemoCardTokens.ExpandToggleIconSpacing),
            modifier =
            Modifier
                .height(MemoCardTokens.ExpandToggleVisualHeight)
                .padding(horizontal = MemoCardTokens.ExpandToggleHorizontalPadding),
        ) {
            Text(
                text = stringResource(label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            LomoIcon(
                icon = LomoIcons.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier =
                Modifier
                    .size(MemoCardTokens.ExpandChevronSize)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
        }
    }
}
