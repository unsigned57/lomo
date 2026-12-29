package com.lomo.app.feature.memo

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import com.lomo.app.R
import com.lomo.app.feature.main.MemoUiMapper
import com.lomo.domain.repository.MemoQueryRepository
import com.lomo.domain.repository.MemoReferenceLink
import com.lomo.ui.component.card.MemoCardMetadataPill
import com.lomo.ui.icon.LomoIcons
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.scope.KoinScope
import org.koin.core.annotation.KoinExperimentalAPI
import org.koin.core.component.getScopeId
import org.koin.core.component.getScopeName

internal class MemoReferenceActions(val quote: (String, String?) -> Unit, val open: (ReferenceLookup) -> Unit)

internal data class ReferenceLookup(val memoId: String, val link: MemoReferenceLink?, val expectedCount: Int)

@OptIn(KoinExperimentalAPI::class)
@Composable
internal fun MemoReferenceHost(
    onQuote: (PendingMemoQuote) -> Unit,
    onJump: (String) -> Unit,
    content: @Composable () -> Unit,
) {
    val queries = koinInject<MemoQueryRepository>()
    val mapper = koinInject<MemoUiMapper>()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val quoteCallback by rememberUpdatedState(onQuote)
    var lookup by remember { mutableStateOf<ReferenceLookup?>(null) }
    var quoting by remember { mutableStateOf(false) }
    val actions = remember(queries, mapper, scope, context) {
        MemoReferenceActions(
            quote = { id, selection ->
                if (!quoting) {
                    quoting = true
                    scope.launch {
                        try {
                            val memo = queries.getMemoById(id)?.takeUnless { it.isDeleted || it.isPending }
                            if (memo == null) {
                                Toast.makeText(context, R.string.reference_missing_item, Toast.LENGTH_SHORT).show()
                            } else {
                                val normalizedSelection = selection?.run { trim().takeIf(String::isNotBlank) }
                                val excerpt =
                                    normalizedSelection ?: extractReferenceCandidatePreviewText(
                                        mapper.plainTextPreview(memo),
                                        memo.content,
                                    )
                                quoteCallback(
                                    PendingMemoQuote(
                                        targetId = memo.id,
                                        timestamp = memo.displayTimestamp().replace('_', '-'),
                                        excerpt = excerpt,
                                        selection = normalizedSelection,
                                    ),
                                )
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(context, R.string.reference_failed, Toast.LENGTH_SHORT).show()
                        } finally {
                            quoting = false
                        }
                    }
                }
            },
            open = { lookup = it },
        )
    }
    KoinScope(
        scopeDefinition = { getOrCreateScope(actions.getScopeId(), actions.getScopeName(), actions) },
        content = content,
    )
    lookup?.let { target ->
        ReferenceSheet(
            target = target,
            onDismiss = { lookup = null },
            onJump = { id ->
                lookup = null
                onJump(id)
            },
            onQuote = { id ->
                lookup = null
                actions.quote(id, null)
            },
        )
    }
}

@Composable
internal fun rememberMemoBacklinkPills(
    id: String,
    count: Int,
    actions: MemoReferenceActions?,
): ImmutableList<MemoCardMetadataPill> {
    if (actions == null || count == 0) return persistentListOf()
    val label = pluralStringResource(R.plurals.reference_backlinks, count, count)
    return remember(id, count, label, actions) {
        persistentListOf(
            MemoCardMetadataPill(
                label = label,
                icon = LomoIcons.Link,
                isError = false,
                onClick = { actions.open(ReferenceLookup(id, link = null, expectedCount = count)) },
            ),
        )
    }
}
