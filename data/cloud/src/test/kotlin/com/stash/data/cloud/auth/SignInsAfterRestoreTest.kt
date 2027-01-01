package com.stash.data.cloud.auth

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.model.ServiceToken
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.core.data.db.entity.CloudFolderEntity
import com.stash.core.data.db.entity.CloudItemEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.CloudProvider
import com.stash.core.model.MusicSource
import com.stash.data.cloud.LibraryAtStart
import com.stash.data.cloud.net.CloudHttp
import com.stash.data.cloud.net.RequestGate
import com.stash.data.cloud.playback.CloudLinkResolver
import com.stash.data.cloud.provider.CloudAuthRequiredException
import com.stash.data.cloud.provider.dropbox.DropboxAuth
import com.stash.data.cloud.provider.dropbox.DropboxProvider
import com.stash.data.cloud.provider.gdrive.MemoryTokenStore
import com.stash.data.cloud.scan.CloudScanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Cloud sign-ins stay on the phone when a backup is restored, kept by the account's row number, and the restored library can have
 * another account under that number. The real DAO and token manager, and a new one for every start of the app.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SignInsAfterRestoreTest {
    private val libraries = mutableListOf<StashDatabase>()
    private val store = MemoryTokenStore()

    /** How many restores there have been, and how many when this version first started. */
    private var swaps = 0L
    private var first = 0L

    /** What Dropbox was asked, by which sign-in. Every folder is empty for it. */
    private val asked = mutableListOf<String>()
    private val dropbox = OkHttpClient.Builder().addInterceptor { chain ->
        asked += chain.request().url.encodedPath.substringAfterLast("/2/") + " as " + chain.request().header("Authorization")!!.removePrefix("Bearer ")
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""{"entries":[],"cursor":"c1","has_more":false}""".toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val refreshed = mutableListOf<String>()
    private val auth = object : ProviderAuth {
        override fun authorizeUrl(state: String, codeChallenge: String) = ""
        override fun parseCallback(uri: String): CallbackResult = CallbackResult.NotMine
        override suspend fun exchangeCode(code: String, verifier: String) = error("not in this test")
        override suspend fun refresh(refreshToken: String): TokenResult {
            refreshed += refreshToken
            return TokenResult("fresh", "rotated", 3600)
        }
        override suspend fun identity(accessToken: String) = error("not in this test")
    }

    @After fun tearDown() = libraries.forEach { it.close() }

    private suspend fun libraryWith(vararg remoteIds: String): StashDatabase {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
        libraries += db
        for (id in remoteIds) db.cloudDao().insertAccount(CloudAccountEntity(provider = "dropbox", remoteId = id, displayName = id, connectedAt = 0))
        return db
    }

    /** The app starts with [db] as its library. */
    private fun start(db: StashDatabase) = CloudTokenManager(
        store, mapOf(CloudProvider.DROPBOX to auth), db.cloudDao(), LibraryAtStart({ swaps }, { first }),
    ).apply { nowSeconds = { 1_000 } }

    private val signIn = TokenResult("access", "refresh", 3600)
    private val key = CloudTokenManager.keyFor(CloudProvider.DROPBOX, 1)

    /** As 0.9.128 kept it: no word of whose it is. */
    private suspend fun keptBy0_9_128() = store.save(key, ServiceToken("access", "refresh", expiresAtEpoch = 9_000), owner = null)

    private suspend fun CloudTokenManager.use() = accessToken(CloudProvider.DROPBOX, 1)

    private suspend fun CloudTokenManager.assertReconnect() {
        assertThat(hasToken(CloudProvider.DROPBOX, 1)).isFalse()
        assertThrows(CloudAuthRequiredException::class.java) { runBlocking { use() } }
    }

    @Test fun `another phone's account under the same number is not signed in`() = runTest {
        start(libraryWith("me")).saveNew(CloudProvider.DROPBOX, 1, "me", signIn)

        swaps++
        val app = start(libraryWith("someone else"))

        app.assertReconnect()
        assertThat(refreshed).isEmpty()
        // Not theirs to lose either: the phone's own backup brings the account back to this number.
        swaps++
        assertThat(start(libraryWith("me")).use()).isEqualTo("access")
    }

    @Test fun `the phone's own older backup is still signed in`() = runTest {
        start(libraryWith("me")).saveNew(CloudProvider.DROPBOX, 1, "me", signIn)

        swaps++
        val app = start(libraryWith("me"))

        assertThat(app.hasToken(CloudProvider.DROPBOX, 1)).isTrue()
        assertThat(app.use()).isEqualTo("access")
    }

    @Test fun `the app that is still running after the swap goes on with the account it had`() = runTest {
        val mine = libraryWith("me")
        val running = start(mine)
        running.saveNew(CloudProvider.DROPBOX, 1, "me", signIn)
        assertThat(running.use()).isEqualTo("access")

        // The listener is still in the folder picker, and a song from Dropbox is playing.
        swaps++
        mine.close()

        assertThat(runCatching { running.use() }.getOrNull()).isEqualTo("access")
        running.nowSeconds = { 100_000 }
        assertThat(runCatching { running.use() }.getOrNull()).isEqualTo("fresh")
        assertThat(store.owners[key]).isEqualTo("me")
    }

    @Test fun `a sign-in from before the update is used, and says whose it is before a restore can change that`() = runTest {
        keptBy0_9_128()
        val mine = libraryWith("me")
        val updated = start(mine)
        assertThat(updated.hasToken(CloudProvider.DROPBOX, 1)).isTrue()
        assertThat(updated.use()).isEqualTo("access")

        updated.nameSignIns()

        assertThat(store.owners[key]).isEqualTo("me")
        assertThat(store.map.getValue(key).refreshToken).isEqualTo("refresh")
        swaps++
        start(libraryWith("someone else")).assertReconnect()
        assertThat(start(libraryWith("me")).use()).isEqualTo("access")
    }

    @Test fun `a sign-in nobody can place after a restore is not used, and gets no name`() = runTest {
        keptBy0_9_128()
        val running = start(libraryWith("me"))

        swaps++
        val app = start(libraryWith("me"))
        app.nameSignIns()

        app.assertReconnect()
        // Nor by the app that was running when the library was swapped.
        running.nameSignIns()
        running.assertReconnect()
        assertThat(store.owners[key]).isNull()
    }

    @Test fun `a sign-in made while the old ones get their name is not written over`() = runTest {
        keptBy0_9_128()
        val read = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val slowStore = object : CloudTokenStore by store {
            override suspend fun get(key: String) = store.get(key).also {
                read.complete(Unit)
                goOn.await()
            }
        }
        val app = CloudTokenManager(slowStore, emptyMap(), libraryWith("me").cloudDao(), LibraryAtStart({ swaps }, { first }))

        val naming = launch { app.nameSignIns() }
        read.await()
        val signingIn = launch { app.saveNew(CloudProvider.DROPBOX, 1, "me", TokenResult("new", "new refresh", 3600)) }
        runCurrent()
        goOn.complete(Unit)
        joinAll(naming, signingIn)

        assertThat(store.map.getValue(key).refreshToken).isEqualTo("new refresh")
        assertThat(store.owners[key]).isEqualTo("me")
    }

    @Test fun `a restore made before the update leaves its sign-in trusted`() = runTest {
        swaps = 1
        first = 1
        keptBy0_9_128()

        val updated = start(libraryWith("me"))
        assertThat(updated.use()).isEqualTo("access")
        updated.nameSignIns()

        assertThat(store.owners[key]).isEqualTo("me")
    }

    @Test fun `a refresh keeps whose sign-in it is`() = runTest {
        val app = start(libraryWith("me"))
        app.saveNew(CloudProvider.DROPBOX, 1, "me", signIn)
        app.nowSeconds = { 100_000 }
        assertThat(app.use()).isEqualTo("fresh")
        assertThat(store.owners[key]).isEqualTo("me")

        // One without an owner has one from then on.
        keptBy0_9_128()
        assertThat(app.use()).isEqualTo("fresh")
        assertThat(store.owners[key]).isEqualTo("me")
        assertThat(store.map.getValue(key).refreshToken).isEqualTo("rotated")
    }

    @Test fun `a scan of an account that isn't signed in asks nothing and removes nothing`() = runTest {
        start(libraryWith("me")).saveNew(CloudProvider.DROPBOX, 1, "me", signIn)
        // The other phone's library: the whole of its Dropbox is picked, with one song in it.
        val theirs = libraryWith("someone else")
        val dao = theirs.cloudDao()
        val folder = dao.insertFolder(CloudFolderEntity(accountId = 1, itemId = "", name = "My files", path = "", addedAt = 1))
        val song = dao.insertScanned(
            TrackEntity(title = "Their song", artist = "A", source = MusicSource.CLOUD, cloudUri = "stash-cloud://dropbox/1/id:song?v=1", stashLikedAt = 5),
            CloudItemEntity(
                trackId = 0, accountId = 1, folderId = folder, itemId = "id:song", name = "song.flac", relativePath = "", parentItemId = null,
                cTag = "1", eTag = null, size = 1, mimeType = null, seenGeneration = 0, scannedAt = 1,
            ),
        )

        swaps++
        val app = start(theirs)
        val provider = DropboxProvider("key", DropboxAuth("key", dropbox), CloudHttp(dropbox, RequestGate(requestsPerSecond = 1000)), app)
        val providers = mapOf(CloudProvider.DROPBOX to provider)
        val scanner = CloudScanner(dao, providers, CloudLinkResolver(providers), { _, _, _ -> error("no file to read") }, { _, _ -> null })

        assertThrows(CloudAuthRequiredException::class.java) { runBlocking { scanner.scan(folder, full = true) } }

        assertThat(asked).isEmpty()
        assertThat(theirs.trackDao().getById(song)).isNotNull()
    }
}
