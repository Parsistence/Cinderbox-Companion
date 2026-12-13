package com.sdvsync.steam

import java.security.MessageDigest

/**
 * Steam can hold the same save file under several paths if it was once uploaded to a wrong one.
 * Reads and writes must agree on which copy counts: the one the desktop game uses.
 */
internal fun canonicalCopy(copies: List<CloudFile>): CloudFile =
    copies.firstOrNull { it.fullPath.contains("%WinAppDataRoaming%") } ?: copies.first()

internal fun planCloudUploads(
    saveFolderName: String,
    files: Map<String, ByteArray>,
    existingFiles: List<CloudFile>
): Map<String, ByteArray> {
    require(
        saveFolderName.isNotBlank() &&
            saveFolderName != "." &&
            saveFolderName != ".." &&
            '/' !in saveFolderName &&
            '\\' !in saveFolderName
    )
    val existing = existingFiles.filter { it.saveFolderName == saveFolderName }
        .groupBy { it.baseName }
        .mapValues { (_, copies) -> canonicalCopy(copies) }
    val directory = existing.values.firstOrNull { it.fullPath.contains("%WinAppDataRoaming%") }
        ?.fullPath?.substringBeforeLast('/')
        ?: existing.values.firstOrNull()?.fullPath?.substringBeforeLast('/')
        ?: "%WinAppDataRoaming%StardewValley/Saves/$saveFolderName"
    return buildMap {
        for ((name, data) in files) {
            require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name)
            val remote = existing[name]
            val sha = MessageDigest.getInstance("SHA-1").digest(data)
            if (remote == null || !remote.sha.contentEquals(sha)) {
                put(remote?.fullPath ?: "$directory/$name", data)
            }
        }
    }
}
