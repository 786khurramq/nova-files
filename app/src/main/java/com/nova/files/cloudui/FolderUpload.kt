package com.nova.files.cloudui

import com.nova.files.cloud.core.AccountSession
import com.nova.files.cloud.core.CloudProviderAdapter
import com.nova.files.cloud.core.ConflictPolicy
import java.io.File

/** Recreates a local folder tree in the cloud and hands every file to [enqueue] with its cloud folder. */
object FolderUpload {
    /**
     * Creates [dir] under [parentId] (a name clash gives a new name, never a merge) and then all of its
     * sub-folders. Symbolic links are skipped. Returns the number of folders created.
     */
    suspend fun upload(
        adapter: CloudProviderAdapter, session: AccountSession, dir: File, parentId: String?, label: String,
        onFolder: (Int) -> Unit = {}, enqueue: suspend (file: File, folderId: String, folderLabel: String) -> Unit,
    ): Int {
        var made = 0
        suspend fun walk(d: File, parent: String?, path: String) {
            onFolder(++made)
            val created = adapter.createFolder(session, parent, d.name, ConflictPolicy.KEEP_BOTH)
            val here = "$path › ${created.name}"
            val kids = d.listFiles().orEmpty().filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }.sortedBy { it.name }
            kids.filter { it.isFile }.forEach { enqueue(it, created.id, here) }
            kids.filter { it.isDirectory }.forEach { walk(it, created.id, here) }
        }
        walk(dir, parentId, label)
        return made
    }
}
