package com.nova.files

import com.nova.files.cloud.core.*
import com.nova.files.cloudui.FolderUpload
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FolderUploadTest {
    /** Records created folders; a name already used in a parent gets " (1)" like the real services. */
    private class FakeCloud : CloudProviderAdapter {
        override val providerId = ProviderId.WEBDAV
        override val capabilities = setOf(Operation.CREATE_FOLDER)
        val folders = mutableListOf<Triple<String, String?, String>>()   // id, parent, name
        override suspend fun profile(session: AccountSession) = AccountProfile("x", "x", null)
        override suspend fun list(session: AccountSession, folderId: String?, cursor: String?) = Page(emptyList(), null)
        override suspend fun createFolder(session: AccountSession, parentId: String?, name: String, conflict: ConflictPolicy): CloudFile {
            assertEquals(ConflictPolicy.KEEP_BOTH, conflict)
            val final = if (folders.any { it.second == parentId && it.third == name }) "$name (1)" else name
            val id = "F${folders.size + 1}"; folders += Triple(id, parentId, final)
            return CloudFile("acc", providerId, id, parentId, final, null, ItemKind.FOLDER, null, null, null, null)
        }
    }

    @Test fun recreatesTreeAndQueuesEveryFileIntoItsFolder() = runBlocking {
        val root = Files.createTempDirectory("up").toFile()
        val top = File(root, "Holiday").apply { mkdirs() }
        File(top, "a.jpg").writeText("a"); File(top, "Day 1").mkdirs(); File(top, "Day 1/b.jpg").writeText("b")
        File(top, "Day 1/Videos").mkdirs(); File(top, "Day 1/Videos/c.mp4").writeText("c"); File(top, "Empty").mkdirs()
        val cloud = FakeCloud(); val session = AccountSession("acc", ProviderId.WEBDAV, OkHttpClient())
        val queued = mutableListOf<Triple<String, String, String>>()
        val made = FolderUpload.upload(cloud, session, top, "P", "My Drive") { f, id, label -> queued += Triple(f.name, id, label) }

        assertEquals(4, made)
        val byName = cloud.folders.associateBy { it.third }
        assertEquals("P", byName["Holiday"]!!.second)
        assertEquals(byName["Holiday"]!!.first, byName["Day 1"]!!.second)
        assertEquals(byName["Day 1"]!!.first, byName["Videos"]!!.second)
        assertEquals(byName["Holiday"]!!.first, byName["Empty"]!!.second)       // empty folders are created too
        assertEquals(setOf(
            Triple("a.jpg", byName["Holiday"]!!.first, "My Drive › Holiday"),
            Triple("b.jpg", byName["Day 1"]!!.first, "My Drive › Holiday › Day 1"),
            Triple("c.mp4", byName["Videos"]!!.first, "My Drive › Holiday › Day 1 › Videos")), queued.toSet())

        // Uploading the same folder again never mixes into the existing one.
        queued.clear()
        FolderUpload.upload(cloud, session, top, "P", "My Drive") { f, id, label -> queued += Triple(f.name, id, label) }
        assertTrue(cloud.folders.any { it.second == "P" && it.third == "Holiday (1)" })
        assertTrue(queued.all { it.third.startsWith("My Drive › Holiday (1)") })
    }
}
