package com.shilapi.xcertplay.update

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** Uses only synthetic byte strings in an app-private Robolectric temporary directory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class UpdateApkExportMediaRaceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var root: File
    private lateinit var provider: SyntheticDownloads
    private lateinit var providerMap: MutableMap<String, ContentProvider?>
    private var hadMediaProvider = false
    private var oldMediaProvider: ContentProvider? = null

    @Before fun setup() {
        root = File(context.cacheDir, "synthetic-update-media-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        @Suppress("UNCHECKED_CAST")
        val registry = ShadowContentResolver::class.java.getDeclaredField("providers").apply { isAccessible = true }
            .get(null) as MutableMap<String, ContentProvider?>
        providerMap = registry
        synchronized(registry) {
            hadMediaProvider = registry.containsKey("media")
            oldMediaProvider = registry["media"]
        }
        provider = SyntheticDownloads(root)
        provider.attachInfo(context, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
    }

    @After fun cleanup() {
        provider.releaseOldPublish.countDown()
        UpdateDownloadAttempt.invalidateAll()
        synchronized(providerMap) {
            if (hadMediaProvider) providerMap["media"] = oldMediaProvider else providerMap.remove("media")
        }
        root.deleteRecursively()
    }

    @Test(timeout = 15000) fun blockedOldPublicationDoesNotBlockNewAttemptAndOnlyOldUriIsDiscarded() {
        val oldInput = File(root, "old/release.apk").apply { parentFile!!.mkdirs(); writeText("synthetic-old") }
        val newInput = File(root, "new/release.apk").apply { parentFile!!.mkdirs(); writeText("synthetic-new") }
        val workers = Executors.newFixedThreadPool(2)
        val old = UpdateDownloadAttempt.begin()
        var newer: UpdateDownloadAttempt.Token? = null
        try {
            val oldResult = workers.submit<UpdateApkExport.Saved?> {
                UpdateApkExport.copy(context, oldInput, { UpdateDownloadAttempt.isCurrent(old) })
            }
            assertTrue("old provider update must be in flight", provider.oldPublishEntered.await(5, TimeUnit.SECONDS))
            val oldUri = requireNotNull(provider.oldUri)
            assertTrue("the old item remains pending while provider update is blocked", provider.rows[oldUri]!!.pending)

            // Ownership changes without waiting for the blocked ContentProvider call.
            val nextOwner = workers.submit<UpdateDownloadAttempt.Token> { UpdateDownloadAttempt.begin() }
            val current = nextOwner.get(2, TimeUnit.SECONDS)
            newer = current
            assertFalse(UpdateDownloadAttempt.isCurrent(old))
            assertTrue(UpdateDownloadAttempt.isCurrent(current))
            val newResult = workers.submit<UpdateApkExport.Saved?> {
                UpdateApkExport.copy(context, newInput, { UpdateDownloadAttempt.isCurrent(current) })
            }
            assertTrue("the new attempt can stage independently", provider.secondInsert.await(5, TimeUnit.SECONDS))
            val newUri = requireNotNull(provider.newUri)
            assertNotEquals(oldUri, newUri)
            val saved = requireNotNull(newResult.get(5, TimeUnit.SECONDS))
            assertEquals(newUri, saved.uri)
            assertFalse("new publication completes while old provider remains blocked", provider.rows[newUri]!!.pending)
            assertTrue("old provider is still blocked", provider.rows[oldUri]!!.pending)

            provider.releaseOldPublish.countDown()
            assertNull("superseded publication is not returned", oldResult.get(5, TimeUnit.SECONDS))
            assertFalse("only the old URI is discarded", provider.rows.containsKey(oldUri))
            assertTrue(provider.deleted.contains(oldUri))
            assertFalse(provider.deleted.contains(newUri))
            val kept = requireNotNull(provider.rows[newUri])
            assertFalse(kept.pending)
            assertEquals("synthetic-new", kept.file.readText())
            // MediaStore can finish publishing an already in-flight update before
            // the ownership recheck deletes it; the protocol provides eventual revocation.
            assertTrue("record the possible old visibility window", provider.published.contains(oldUri))
            assertTrue(provider.published.contains(newUri))
        } finally {
            provider.releaseOldPublish.countDown()
            newer?.let(UpdateDownloadAttempt::invalidate)
            UpdateDownloadAttempt.invalidate(old)
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private class SyntheticDownloads(private val root: File) : ContentProvider() {
        class Row(val file: File, val name: String, @Volatile var pending: Boolean)
        val rows = ConcurrentHashMap<Uri, Row>()
        val published = CopyOnWriteArrayList<Uri>()
        val deleted = CopyOnWriteArrayList<Uri>()
        val oldPublishEntered = CountDownLatch(1)
        val releaseOldPublish = CountDownLatch(1)
        val secondInsert = CountDownLatch(1)
        private val ids = AtomicLong()
        @Volatile var oldUri: Uri? = null
        @Volatile var newUri: Uri? = null

        override fun onCreate() = true
        override fun getType(uri: Uri): String = "application/vnd.android.package-archive"
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = ids.incrementAndGet()
            val result = ContentUris.withAppendedId(uri, id)
            val input = requireNotNull(values)
            val name = requireNotNull(input.getAsString(MediaStore.Downloads.DISPLAY_NAME))
            assertEquals(1, requireNotNull(input.getAsInteger(MediaStore.Downloads.IS_PENDING)).toInt())
            rows[result] = Row(File(root, "provider-$id"), name, true)
            if (id == 1L) oldUri = result else if (id == 2L) { newUri = result; secondInsert.countDown() }
            return result
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            assertEquals("wt", mode)
            val row = requireNotNull(rows[uri])
            return ParcelFileDescriptor.open(row.file, ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE)
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            assertEquals(0, requireNotNull(values?.getAsInteger(MediaStore.Downloads.IS_PENDING)).toInt())
            if (uri == oldUri) {
                oldPublishEntered.countDown()
                check(releaseOldPublish.await(5, TimeUnit.SECONDS))
            }
            val row = rows[uri] ?: return 0
            row.pending = false
            published.add(uri)
            return 1
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleted.add(uri)
            val row = rows.remove(uri) ?: return 0
            row.file.delete()
            return 1
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            val row = rows[uri] ?: return null
            val columns = projection ?: arrayOf(MediaStore.Downloads.DISPLAY_NAME)
            return MatrixCursor(columns).apply { addRow(columns.map { if (it == MediaStore.Downloads.DISPLAY_NAME) row.name else null }) }
        }
    }
}
