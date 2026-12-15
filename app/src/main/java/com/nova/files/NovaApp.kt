package com.nova.files

import android.app.Application
import com.nova.files.core.DeviceProfile
import com.nova.files.core.FileRepository
import com.nova.files.core.SettingsRepository
import com.nova.files.transfer.AndroidIdentityKey
import com.nova.files.transfer.HistoryStore
import com.nova.files.transfer.TransferManager
import com.nova.files.transfer.TransferService
import com.nova.files.transfer.TrustStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Manual dependency container – small, explicit, no reflection. */
class AppContainer(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val profile = DeviceProfile.detect(app)
    val settings = SettingsRepository(app, scope)
    val files = FileRepository(app)
    val identity = AndroidIdentityKey()
    val trust = TrustStore(app)
    val history = HistoryStore(app)
    val thumbs = com.nova.files.thumbs.ThumbnailLoader(app)
    val cloud = com.nova.files.cloudui.CloudRuntime(app, scope)
    val transfers = TransferManager(app, scope, settings, profile, identity, trust, history, cloud.queue)
    val direct by lazy { com.nova.files.transfer.DirectConnection(app, scope, transfers) }

    init {
        // After a network change (e.g. VPN on/off) drop pooled cloud connections that may now be dead.
        transfers.networkListeners += { runCatching { cloud.http.base.connectionPool.evictAll() } }
    }
    val localSearch by lazy { com.nova.files.search.LocalSearch(app, files) }
    val searchHistory by lazy { com.nova.files.search.SearchHistory(app) }
    val cleaner by lazy { com.nova.files.core.cleaner.CleanerRuntime(app, scope, settings) }
    val apks by lazy { com.nova.files.apk.ApkManager(app) }
    val installer by lazy { com.nova.files.apk.ApkInstaller(app) }
}

class NovaApp : Application() {
    lateinit var container: AppContainer; private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        TransferService.createChannels(this)
        container.transfers.start()
    }
}
