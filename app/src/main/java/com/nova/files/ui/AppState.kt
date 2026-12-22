package com.nova.files.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import com.nova.files.transfer.protocol.SendItem
import java.io.File

enum class Tab(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Rounded.SpaceDashboard),
    FILES("Files", Icons.Rounded.Folder),
    TRANSFER("Transfer", Icons.Rounded.WifiTethering),
    CLEANER("Cleaner", Icons.Rounded.CleaningServices),
    APKS("APKs", Icons.Rounded.Android),
    CLOUD("Cloud", Icons.Rounded.Cloud),
}

data class PendingSend(val items: List<SendItem>, val sources: List<String>, val label: String)

/** Request for the cloud browser to open a folder of an account (from Universal Search). */
data class CloudJump(val accountId: String, val folderId: String?, val name: String)

data class Clipboard(val files: List<File>, val move: Boolean)

/** UI-level state shared between screens (not persisted). */
class AppState {
    var tab by mutableStateOf(Tab.HOME)
    var showSettings by mutableStateOf(false)
    var showRecycleBin by mutableStateOf(false)
    var showSearch by mutableStateOf(false)
    var pendingSend by mutableStateOf<PendingSend?>(null)
    var clipboard by mutableStateOf<Clipboard?>(null)
    /** Request for the Files screen to open a directory. */
    var openDir by mutableStateOf<File?>(null)

    /** Cloud account currently open in the browser (null = account centre). */
    var cloudAccount by mutableStateOf<String?>(null)
    /** Last folder browsed per account: default upload destination from Files. accountId -> (folderId, name) */
    val cloudFolders = androidx.compose.runtime.mutableStateMapOf<String, Pair<String?, String>>()
    var cloudJump by mutableStateOf<CloudJump?>(null)

    fun openFolder(dir: File) { openDir = dir; tab = Tab.FILES; showSettings = false; showSearch = false }
}
