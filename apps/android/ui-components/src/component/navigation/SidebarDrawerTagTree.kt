package com.lomo.ui.component.navigation

import androidx.compose.runtime.snapshots.SnapshotStateList

internal object SidebarDrawerTagTree

internal data class TagNode(
    val name: String,
    val fullPath: String,
    val count: Int? = null,
    val children: List<TagNode> = emptyList(),
)

internal data class VisibleTagRow(val node: TagNode, val level: Int)

internal fun buildTagTree(tags: List<SidebarTag>, rootOrder: List<String> = emptyList()): List<TagNode> {
    val rootNodes = mutableListOf<MutableTagNode>()
    val rootByName = HashMap<String, MutableTagNode>()
    val tagMap = HashMap<String, Int>(tags.size)
    tags.forEach { tag -> tagMap[tag.name] = tag.count }

    tags.sortedBy { it.name }.forEach { tag ->
        insertTagPath(rootNodes, rootByName, tag, tagMap)
    }

    val nodes = rootNodes.map { it.toImmutable() }
    if (rootOrder.isEmpty()) return nodes

    val orderIndex = HashMap<String, Int>(rootOrder.size)
    rootOrder.forEachIndexed { index, name -> orderIndex[name] = index }
    return nodes
        .withIndex()
        .sortedBy { (index, node) -> orderIndex[node.name] ?: (rootOrder.size + index) }
        .map { it.value }
}

internal fun visibleTagRows(tagTree: List<TagNode>, expandedNodePaths: Set<String>): List<VisibleTagRow> = buildList {
    tagTree.forEach { node ->
        addVisibleTagRows(
            node = node,
            level = 0,
            expandedNodePaths = expandedNodePaths,
        )
    }
}

private fun MutableList<VisibleTagRow>.addVisibleTagRows(node: TagNode, level: Int, expandedNodePaths: Set<String>) {
    add(VisibleTagRow(node = node, level = level))
    if (node.fullPath !in expandedNodePaths) return

    node.children.forEach { child ->
        addVisibleTagRows(
            node = child,
            level = level + 1,
            expandedNodePaths = expandedNodePaths,
        )
    }
}

internal fun applyReorderableTagMove(tagTree: SnapshotStateList<TagNode>, fromKey: Any?, toKey: Any?): Boolean {
    val fromPath = fromKey as? String ?: return false
    val toPath = toKey as? String ?: return false
    val fromIndex = tagTree.indexOfFirst { it.fullPath == fromPath }
    val toIndex = tagTree.indexOfFirst { it.fullPath == toPath }
    if (fromIndex < 0 || toIndex < 0 || fromIndex == toIndex) return false
    tagTree.add(toIndex, tagTree.removeAt(fromIndex))
    return true
}

private fun insertTagPath(
    rootNodes: MutableList<MutableTagNode>,
    rootByName: HashMap<String, MutableTagNode>,
    tag: SidebarTag,
    tagMap: Map<String, Int>,
) {
    val parts = tag.name.split("/")

    fun insertAt(
        levelNodes: MutableList<MutableTagNode>,
        levelByName: HashMap<String, MutableTagNode>,
        index: Int,
        currentPath: String,
    ) {
        if (index >= parts.size) return
        val part = parts[index]
        val path = if (index == 0) part else "$currentPath/$part"

        val existingNode = levelByName[part]
        val node =
            existingNode ?: MutableTagNode(
                name = part,
                fullPath = path,
                count = resolveTagNodeCount(path, tag, tagMap),
            ).also { created ->
                levelNodes.add(created)
                levelByName[part] = created
            }

        if (path == tag.name) {
            node.count = tag.count
        }
        insertAt(levelNodes = node.children, levelByName = node.childrenByName, index = index + 1, currentPath = path)
    }

    insertAt(levelNodes = rootNodes, levelByName = rootByName, index = 0, currentPath = "")
}

private fun resolveTagNodeCount(currentPath: String, tag: SidebarTag, tagMap: Map<String, Int>): Int? =
    if (currentPath == tag.name) tag.count else tagMap[currentPath]

private class MutableTagNode(
    val name: String,
    val fullPath: String,
    var count: Int? = null,
    val children: MutableList<MutableTagNode> = mutableListOf(),
    val childrenByName: HashMap<String, MutableTagNode> = HashMap(),
) {
    fun toImmutable(): TagNode = TagNode(name, fullPath, count, children.map { it.toImmutable() })
}
