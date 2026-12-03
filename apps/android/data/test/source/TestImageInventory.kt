package com.lomo.data.source

internal suspend fun MediaStorageBackend.listImageFiles(): List<Pair<String, String>> = buildList {
    visitImageFiles { path, location -> add(path to location) }
}

internal suspend fun MediaStorageDataSource.listImageFiles(
    selection: MediaStorageSelection,
): List<Pair<String, String>> = buildList { visitImageFiles(selection) { path, location -> add(path to location) } }
