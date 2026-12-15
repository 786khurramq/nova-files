package com.nova.files.cloud

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.nova.files.cloud.accounts.AccountHealth
import com.nova.files.cloud.accounts.AccountRepository
import com.nova.files.cloud.accounts.StorageLevel
import com.nova.files.cloud.auth.Credentials
import com.nova.files.cloud.core.AccountProfile
import com.nova.files.cloud.core.ProviderId
import com.nova.files.cloud.db.AuthStatus
import com.nova.files.cloud.db.CloudDatabase
import com.nova.files.cloud.db.ConnectionStatus
import com.nova.files.cloud.net.CloudHttp
import com.nova.files.cloud.providers.dropbox.DropboxProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountHealthTest {
    private lateinit var db: CloudDatabase
    private lateinit var server: MockWebServer
    private lateinit var repo: AccountRepository

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), CloudDatabase::class.java).allowMainThreadQueries().build()
        server = MockWebServer().apply { start() }
        val base = server.url("").toString().trimEnd('/')
        repo = AccountRepository(db, credentialStore(), CloudHttp(), mapOf(ProviderId.DROPBOX to DropboxProvider(api = base, content = base)))
    }
    @After fun tearDown() { db.close(); server.shutdown() }

    private fun profile() = MockResponse().setBody("""{"account_id":"dbid:1","name":{"display_name":"Me"},"email":"me@x.com"}""")
    private fun space(used: Long, total: Long) = MockResponse().setBody("""{"used":$used,"allocation":{".tag":"individual","allocated":$total}}""")

    @Test fun healthyAccountRefreshesQuotaAndTwoAccountsStaySeparate() = runBlocking {
        val a = repo.connect(ProviderId.DROPBOX, AccountProfile("dbid:1", "Me", "me@x.com"), Credentials.OAuth("t1", "r1", Long.MAX_VALUE))
        val b = repo.connect(ProviderId.DROPBOX, AccountProfile("dbid:2", "Work", "w@x.com"), Credentials.OAuth("t2", "r2", Long.MAX_VALUE))
        server.enqueue(profile()); server.enqueue(space(900, 1000))
        assertEquals(AccountHealth.Kind.OK, repo.checkHealth(a.id).kind)
        val ua = repo.get(a.id)!!
        assertEquals(900L, ua.quotaUsed); assertEquals(1000L, ua.quotaTotal); assertEquals(ConnectionStatus.ONLINE, ua.connectionStatus)
        assertEquals(StorageLevel.ALMOST_FULL, StorageLevel.of(ua.quotaUsed, ua.quotaTotal))
        assertNull("other account untouched", repo.get(b.id)!!.quotaTotal)
        assertEquals("Bearer t1", server.takeRequest().getHeader("Authorization"))
        // Just checked: not due again; the never-checked account is.
        assertEquals(listOf(b.id), repo.dueForCheck(repo.all()).map { it.id })
    }

    @Test fun offlineIsReportedWithoutLosingSignIn() = runBlocking {
        val a = repo.connect(ProviderId.DROPBOX, AccountProfile("dbid:1", "Me", null), Credentials.OAuth("t1", "r1", Long.MAX_VALUE))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val h = repo.checkHealth(a.id)
        assertEquals(AccountHealth.Kind.OFFLINE, h.kind)
        val u = repo.get(a.id)!!
        assertEquals(ConnectionStatus.OFFLINE, u.connectionStatus); assertEquals(AuthStatus.OK, u.authStatus)
        assertTrue("offline accounts are re-checked", repo.dueForCheck(repo.all()).any { it.id == a.id })
        // Back online: healthy again.
        server.enqueue(profile()); server.enqueue(space(10, 1000))
        assertEquals(AccountHealth.Kind.OK, repo.checkHealth(a.id).kind)
        assertEquals(ConnectionStatus.ONLINE, repo.get(a.id)!!.connectionStatus)
    }

    @Test fun revokedSignInNeedsReconnectAndIsNotRecheckedAutomatically() = runBlocking {
        val a = repo.connect(ProviderId.DROPBOX, AccountProfile("dbid:1", "Me", null), Credentials.OAuth("t1", null, Long.MAX_VALUE))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error_summary":"invalid_access_token/"}"""))
        assertEquals(AccountHealth.Kind.RECONNECT, repo.checkHealth(a.id).kind)
        assertEquals(AuthStatus.NEEDS_RECONNECT, repo.get(a.id)!!.authStatus)
        assertTrue(repo.dueForCheck(repo.all()).isEmpty())
    }

    @Test fun storageLevels() {
        assertEquals(StorageLevel.UNKNOWN, StorageLevel.of(null, 100))
        assertEquals(StorageLevel.UNKNOWN, StorageLevel.of(5, 0))
        assertEquals(StorageLevel.NORMAL, StorageLevel.of(89, 100))
        assertEquals(StorageLevel.ALMOST_FULL, StorageLevel.of(90, 100))
        assertEquals(StorageLevel.FULL, StorageLevel.of(100, 100))
        assertEquals(StorageLevel.FULL, StorageLevel.of(120, 100))
    }
}
