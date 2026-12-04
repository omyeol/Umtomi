/*
 *     Umtomi, Hitomi.la viewer for Android
 *     Copyright (C) 2020  tom5079
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package xyz.sabok.umtomi.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.TaskStackBuilder
import androidx.core.content.ContextCompat
import xyz.sabok.umtomi.util.LocalDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.ResponseBody
import okio.*
import xyz.sabok.umtomi.*
import xyz.sabok.umtomi.ui.ReaderActivity
import xyz.sabok.umtomi.util.*
import xyz.sabok.umtomi.util.downloader.Cache
import xyz.sabok.umtomi.util.downloader.DownloadManager
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.log10

private typealias ProgressListener = (DownloadService.Tag, Long, Long, Boolean) -> Unit
class DownloadService : Service() {
    data class Tag(val galleryID: Int, val index: Int, val startId: Int? = null)

    //region Notification
    private val notificationManager by lazy {
        NotificationManagerCompat.from(this)
    }

    private val serviceNotification by lazy {
        NotificationCompat.Builder(this, "downloader")
            .setContentTitle(getString(R.string.downloader_running))
            .setProgress(0, 0, false)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
    }

    private val notification = ConcurrentHashMap<Int, NotificationCompat.Builder?>()

    private fun initNotification(galleryID: Int) {
        val intent = Intent(this, ReaderActivity::class.java)
            .putExtra("galleryID", galleryID)

        val pendingIntent = TaskStackBuilder.create(this).run {
            addNextIntentWithParentStack(intent)
            getPendingIntent(galleryID, PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        }
        val action =
            NotificationCompat.Action.Builder(0, getText(android.R.string.cancel),
                PendingIntent.getService(
                    this,
                    R.id.notification_download_cancel_action.normalizeID(),
                    Intent(this, DownloadService::class.java)
                        .putExtra(KEY_COMMAND, COMMAND_CANCEL)
                        .putExtra(KEY_ID, galleryID),
                    PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
            ).build()

        notification[galleryID] = NotificationCompat.Builder(this, "download").apply {
            setContentTitle(getString(R.string.reader_loading))
            setContentText(getString(R.string.reader_notification_text))
            setSmallIcon(R.drawable.ic_notification)
            setContentIntent(pendingIntent)
            addAction(action)
            setProgress(0, 0, true)
            setOngoing(true)
        }

        notify(galleryID)
    }

    @SuppressLint("RestrictedApi", "MissingPermission")
    private fun notify(galleryID: Int) {
        val max = progress[galleryID]?.size ?: 0
        val progress = progress[galleryID]?.count { it == Float.POSITIVE_INFINITY } ?: 0

        val notification = notification[galleryID] ?: return

        if (!checkNotificationEnabled(this)) return

        if (isCompleted(galleryID)) {
            notification
                .setContentText(getString(R.string.reader_notification_complete))
                .setProgress(0, 0, false)
                .setOngoing(false)
                .mActions.clear()

            notificationManager.cancel(galleryID)
        } else
            notification
                .setProgress(max, progress, false)
                .setContentText("$progress/$max")

        if (DownloadManager.getInstance(this).getDownloadFolder(galleryID) != null || galleryID == priority)
            notification.let { notificationManager.notify(galleryID, it.build()) }
        else
            notificationManager.cancel(galleryID)
    }
    //endregion

    //region ProgressListener
    @Suppress("UNCHECKED_CAST")
    private val progressListener: ProgressListener = { (galleryID, index), bytesRead, contentLength, done ->
        if (!done && progress[galleryID]?.get(index)?.isFinite() == true)
            progress[galleryID]?.set(index, bytesRead * 100F / contentLength)
    }

    private class ProgressResponseBody(
        val tag: Any?,
        val responseBody: ResponseBody,
        val progressListener : ProgressListener
    ) : ResponseBody() {
        private var bufferedSource : BufferedSource? = null

        override fun contentLength() = responseBody.contentLength()
        override fun contentType() = responseBody.contentType()

        override fun source(): BufferedSource {
            if (bufferedSource == null)
                bufferedSource = Okio.buffer(source(responseBody.source()))

            return bufferedSource!!
        }

        private fun source(source: Source) = object: ForwardingSource(source) {
            var totalBytesRead = 0L

            override fun read(sink: Buffer, byteCount: Long): Long {
                val bytesRead = super.read(sink, byteCount)

                totalBytesRead += if (bytesRead == -1L) 0L else bytesRead
                progressListener.invoke(tag as Tag, totalBytesRead, responseBody.contentLength(), bytesRead == -1L)

                return bytesRead
            }
        }
    }

    private val interceptor: UmtomiInterceptor = { chain ->
        val request = chain.request()
        if (chain.call().isCanceled) throw IOException("Canceled")

        var response = kotlin.runCatching {
            chain.proceed(request)
        }.getOrNull()
        var limit = 10

        while (response?.isSuccessful != true) {
            if (chain.call().isCanceled) {
                response?.close()
                throw IOException("Canceled")
            }
            val code = response?.code()
            response?.close()
            if (code == 503) {
                Thread.sleep(200)
            } else if (--limit < 0)
                break

            if (chain.call().isCanceled) throw IOException("Canceled")
            response = kotlin.runCatching {
                chain.proceed(request)
            }.getOrNull()
        }

        if (chain.call().isCanceled) {
            response?.close()
            throw IOException("Canceled")
        }

        if (response == null)
            response = chain.proceed(request)

        response!!.newBuilder()
            .body(response.body()?.let {
                ProgressResponseBody(request.tag(), it, progressListener)
            }).build()
    }
    //endregion

    //region Downloader
    /**
    * KEY
    *  primary galleryID
    *  secondary index
    * PRIMARY VALUE
    *  MutableList -> Download in progress
    *  null -> Loading / Gallery doesn't exist
    * SECONDARY VALUE
    *  0 <= value < 100 -> Download in progress
    *  Float.POSITIVE_INFINITY -> Download completed
    */
    val progress = ConcurrentHashMap<Int, MutableList<Float>>()
    var priority = 0
    private val fullDownloadGalleries = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val windowMutex = Mutex()
    private val windowGeneration = AtomicLong(0L)

    private fun isOfflineDownload(galleryID: Int): Boolean =
        fullDownloadGalleries.contains(galleryID) ||
            DownloadManager.getInstance(this).getDownloadFolder(galleryID) != null

    fun isCompleted(galleryID: Int) = progress[galleryID]?.toList()?.all { it == Float.POSITIVE_INFINITY } == true

    private val callback = object: Callback {

        override fun onFailure(call: Call, e: IOException) {
            Log.d("UMTOMID", "ONFAILURE ${call.request().tag()}, ${e}")
            LocalDiagnostics.recordException(e)

            if (e.message?.contains("cancel", true) == false) {
                val galleryID = (call.request().tag() as Tag).galleryID
            }
        }

        override fun onResponse(call: Call, response: Response) {
            val (galleryID, index, startId) = call.request().tag() as Tag
            val ext = call.request().url().encodedPath().split('.').last()

            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    val image = response.also { if (it.code() != 200) throw IOException( "$galleryID $index ${response.request().url()} CODE ${it.code()}" ) }.body()?.use { it.bytes() } ?: throw Exception("Response null")
                    val padding = ceil(progress[galleryID]?.size?.let { log10(it.toFloat()) } ?: 0F).toInt()

                    Cache.getInstance(this@DownloadService, galleryID)
                        .putImage(index, "${index.toString().padStart(padding, '0')}.$ext", image)

                    progress[galleryID]?.set(index, Float.POSITIVE_INFINITY)
                    notify(galleryID)

                    if (isCompleted(galleryID)) {
                        if (DownloadManager.getInstance(this@DownloadService)
                                .getDownloadFolder(galleryID) != null
                        )
                            Cache.getInstance(this@DownloadService, galleryID).moveToDownload()

                        fullDownloadGalleries.remove(galleryID)
                        startId?.let { stopSelf(it) }
                    }
                }.onFailure {
                    LocalDiagnostics.recordException(it)
                }
            }
        }
    }

    fun cancel(startId: Int? = null) {
        client.dispatcher().queuedCalls().filter {
            it.request().tag() is Tag
        }.forEach {
            (it.request().tag() as? Tag)?.startId?.let { stopSelf(it) }
            it.cancel()
        }
        client.dispatcher().runningCalls().filter {
            it.request().tag() is Tag
        }.forEach {
            (it.request().tag() as? Tag)?.startId?.let { stopSelf(it) }
            it.cancel()
        }

        progress.clear()
        fullDownloadGalleries.clear()
        notification.clear()
        notificationManager.cancelAll()

        startId?.let { stopSelf(it) }
    }

    fun cancel(galleryID: Int, startId: Int? = null) {
        client.dispatcher().queuedCalls().filter {
            (it.request().tag() as? Tag)?.galleryID == galleryID
        }.forEach {
            (it.request().tag() as? Tag)?.startId?.let { stopSelf(it) }
            it.cancel()
        }
        client.dispatcher().runningCalls().filter {
            (it.request().tag() as? Tag)?.galleryID == galleryID
        }.forEach {
            (it.request().tag() as? Tag)?.startId?.let { stopSelf(it) }
            it.cancel()
        }

        progress.remove(galleryID)
        fullDownloadGalleries.remove(galleryID)
        notification.remove(galleryID)
        notificationManager.cancel(galleryID)

        startId?.let { stopSelf(it) }
    }

    fun delete(galleryID: Int, startId: Int? = null) = CoroutineScope(Dispatchers.IO).launch {
        cancel(galleryID)
        DownloadManager.getInstance(this@DownloadService).deleteDownloadFolder(galleryID)
        Cache.delete(this@DownloadService, galleryID)

        startId?.let { stopSelf(it) }
    }

    fun download(galleryID: Int, priority: Boolean = false, startId: Int? = null, anchorPage: Int = 0): Job = CoroutineScope(Dispatchers.IO).launch {
        fullDownloadGalleries.add(galleryID)
        if (DownloadManager.getInstance(this@DownloadService).isDownloading(galleryID))
            return@launch

        cleanCache(this@DownloadService)

        val cache = Cache.getInstance(this@DownloadService, galleryID)

        initNotification(galleryID)

        val galleryInfo = cache.getGalleryInfo()

        // Gallery doesn't exist
        if (galleryInfo == null) {
            delete(galleryID)
            progress[galleryID] = mutableListOf()
            return@launch
        }

        histories.add(galleryID)

        progress[galleryID] = MutableList(galleryInfo.files.size) { 0F }

        cache.metadata.imageList?.let {
            it.forEachIndexed { index, image ->
                progress[galleryID]?.set(index, if (image != null) Float.POSITIVE_INFINITY else 0F)
            }
        }

        if (isCompleted(galleryID)) {
            if (DownloadManager.getInstance(this@DownloadService).getDownloadFolder(galleryID) != null)
                Cache.getInstance(this@DownloadService, galleryID).moveToDownload()

            fullDownloadGalleries.remove(galleryID)
            notificationManager.cancel(galleryID)
            startId?.let { stopSelf(it) }
            return@launch
        }

        notification[galleryID]?.setContentTitle(galleryInfo.title.ellipsize(32))
        notify(galleryID)

        val queuedOffline = mutableSetOf<Int>()

        if (priority) {
            client.dispatcher().queuedCalls().forEach {
                val queuedID = (it.request().tag() as? Tag)?.galleryID ?: return@forEach
                if (queuedID == galleryID) return@forEach

                if (isOfflineDownload(queuedID)) {
                    if (queuedOffline.add(queuedID))
                        cancel(queuedID)
                } else {
                    it.cancel()
                }
            }
        }

        enqueuePages(galleryID, galleryInfo.getRequestBuilders(), startId, anchorPage)

        queuedOffline.forEach { download(it) }
    }

    /**
     * Windowed reader loader: for non-offline reader tabs, loads only [anchorPage - before .. anchorPage + after]
     * around the currently viewed page, cancels out-of-window calls and inactive transient tabs, and keeps
     * in-window active downloads running without thrashing. Explicit offline downloads continue downloading in full.
     */
    fun loadWindow(
        galleryID: Int,
        anchorPage: Int,
        startId: Int? = null,
        before: Int = DEFAULT_WINDOW_BEFORE,
        after: Int = DEFAULT_WINDOW_AFTER,
    ): Job {
        val generation = windowGeneration.incrementAndGet()
        return CoroutineScope(Dispatchers.IO).launch {
            windowMutex.withLock {
                if (windowGeneration.get() != generation) {
                    startId?.let { stopSelf(it) }
                    return@withLock
                }

                if (isOfflineDownload(galleryID)) {
                    if (progress[galleryID] == null) {
                        download(galleryID, priority = true, startId = startId, anchorPage = anchorPage)
                    } else {
                        reprioritize(galleryID, anchorPage, startId)
                    }
                    return@withLock
                }

                // Cancel queued/running calls from other inactive transient reader tabs so multiple open tabs
                // never flood OkHttp's connection pool or stall the currently viewed page.
                val pausedOffline = mutableSetOf<Int>()
                val cancelOtherTransient: (Call) -> Unit = { call ->
                    val tag = call.request().tag() as? Tag
                    if (tag != null && tag.galleryID != galleryID && !isOfflineDownload(tag.galleryID)) {
                        call.cancel()
                        notification.remove(tag.galleryID)
                        notificationManager.cancel(tag.galleryID)
                    }
                }
                client.dispatcher().queuedCalls().forEach { call ->
                    val tag = call.request().tag() as? Tag ?: return@forEach
                    if (tag.galleryID == galleryID) return@forEach
                    if (isOfflineDownload(tag.galleryID)) {
                        if (pausedOffline.add(tag.galleryID)) {
                            cancel(tag.galleryID)
                        }
                    } else {
                        cancelOtherTransient(call)
                    }
                }
                client.dispatcher().runningCalls().forEach(cancelOtherTransient)

                cleanCache(this@DownloadService)

                val cache = Cache.getInstance(this@DownloadService, galleryID)
                val galleryInfo = cache.getGalleryInfo()

                if (windowGeneration.get() != generation) {
                    pausedOffline.forEach { download(it) }
                    startId?.let { stopSelf(it) }
                    return@withLock
                }

                if (galleryInfo == null) {
                    delete(galleryID)
                    progress[galleryID] = mutableListOf()
                    pausedOffline.forEach { download(it) }
                    return@withLock
                }

                histories.add(galleryID)

                val existingProgress = progress[galleryID]
                if (existingProgress == null || existingProgress.size != galleryInfo.files.size) {
                    val fresh = MutableList(galleryInfo.files.size) { 0F }
                    cache.metadata.imageList?.forEachIndexed { index, image ->
                        if (index < fresh.size && image != null) {
                            fresh[index] = Float.POSITIVE_INFINITY
                        }
                    }
                    progress[galleryID] = fresh
                }

                if (isCompleted(galleryID)) {
                    notificationManager.cancel(galleryID)
                    pausedOffline.forEach { download(it) }
                    startId?.let { stopSelf(it) }
                    return@withLock
                }

                val windowOrder = LastReadPages.readerWindowOrder(galleryInfo.files.size, anchorPage, before, after)
                val windowSet = windowOrder.toHashSet()
                val activeIndices = mutableSetOf<Int>()

                val filterOwnCalls: (Call) -> Unit = { call ->
                    val tag = call.request().tag() as? Tag
                    if (tag != null && tag.galleryID == galleryID) {
                        if (tag.index !in windowSet) {
                            call.cancel()
                        } else if (!call.isCanceled) {
                            activeIndices.add(tag.index)
                        }
                    }
                }
                client.dispatcher().queuedCalls().forEach(filterOwnCalls)
                client.dispatcher().runningCalls().forEach(filterOwnCalls)

                val missingIndices = windowOrder.filter { index ->
                    progress[galleryID]?.getOrNull(index)?.isInfinite() != true && index !in activeIndices
                }

                if (missingIndices.isNotEmpty()) {
                    val requests = galleryInfo.getRequestBuilders()
                    if (windowGeneration.get() == generation) {
                        for (index in missingIndices) {
                            if (index in requests.indices && progress[galleryID]?.getOrNull(index)?.isInfinite() != true) {
                                val request = requests[index].tag(Tag(galleryID, index, startId)).build()
                                client.newCall(request).enqueue(callback)
                            }
                        }
                    }
                }

                pausedOffline.forEach { download(it) }
            }
        }
    }

    private fun enqueuePages(
        galleryID: Int,
        requests: List<okhttp3.Request.Builder>,
        startId: Int?,
        anchorPage: Int,
    ) {
        val order = if (anchorPage > 0) LastReadPages.readerLoadOrder(requests.size, anchorPage) else requests.indices.toList()
        for (index in order) {
            if (progress[galleryID]?.getOrNull(index)?.isInfinite() == false) {
                val request = requests[index].tag(Tag(galleryID, index, startId)).build()
                client.newCall(request).enqueue(callback)
            }
        }
    }

    fun reprioritize(galleryID: Int, anchorPage: Int, startId: Int? = null) = CoroutineScope(Dispatchers.IO).launch {
        if (anchorPage < 0 || isCompleted(galleryID)) return@launch
        val galleryInfo = Cache.getInstance(this@DownloadService, galleryID).getGalleryInfo() ?: return@launch
        client.dispatcher().queuedCalls().filter {
            (it.request().tag() as? Tag)?.galleryID == galleryID
        }.forEach { it.cancel() }
        client.dispatcher().runningCalls().filter {
            (it.request().tag() as? Tag)?.galleryID == galleryID
        }.forEach { it.cancel() }
        if (progress[galleryID] == null) {
            if (isOfflineDownload(galleryID)) {
                download(galleryID, priority = true, startId = startId, anchorPage = anchorPage)
            } else {
                loadWindow(galleryID, anchorPage, startId)
            }
            return@launch
        }
        if (isOfflineDownload(galleryID)) {
            enqueuePages(galleryID, galleryInfo.getRequestBuilders(), startId, anchorPage)
        } else {
            loadWindow(galleryID, anchorPage, startId)
        }
    }
    //endregion

    companion object {
        const val KEY_COMMAND = "COMMAND"   // String
        const val KEY_ID = "ID"             // Int
        const val KEY_PRIORITY = "PRIORITY" // Boolean
        const val KEY_ANCHOR = "ANCHOR"     // Int

        const val COMMAND_DOWNLOAD = "DOWNLOAD"
        const val COMMAND_LOAD_WINDOW = "LOAD_WINDOW"
        const val COMMAND_CANCEL = "CANCEL"
        const val COMMAND_DELETE = "DELETE"
        const val COMMAND_REPRIORITIZE = "REPRIORITIZE"

        const val DEFAULT_WINDOW_BEFORE = 4
        const val DEFAULT_WINDOW_AFTER = 8

        private fun command(context: Context, extras: Intent.() -> Unit) {
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java).apply(extras))
        }

        fun download(context: Context, galleryID: Int, priority: Boolean = false, anchorPage: Int = 0) {
            command(context) {
                putExtra(KEY_COMMAND, COMMAND_DOWNLOAD)
                putExtra(KEY_PRIORITY, priority)
                putExtra(KEY_ID, galleryID)
                putExtra(KEY_ANCHOR, anchorPage)
            }
        }

        fun loadWindow(context: Context, galleryID: Int, anchorPage: Int) {
            command(context) {
                putExtra(KEY_COMMAND, COMMAND_LOAD_WINDOW)
                putExtra(KEY_ID, galleryID)
                putExtra(KEY_ANCHOR, anchorPage.coerceAtLeast(0))
            }
        }

        fun reprioritize(context: Context, galleryID: Int, anchorPage: Int) {
            command(context) {
                putExtra(KEY_COMMAND, COMMAND_REPRIORITIZE)
                putExtra(KEY_ID, galleryID)
                putExtra(KEY_ANCHOR, anchorPage)
            }
        }

        fun cancel(context: Context, galleryID: Int? = null) {
            command(context) {
                putExtra(KEY_COMMAND, COMMAND_CANCEL)
                galleryID?.let { putExtra(KEY_ID, it) }
            }
        }

        fun delete(context: Context, galleryID: Int) {
            command(context) {
                putExtra(KEY_COMMAND, COMMAND_DELETE)
                putExtra(KEY_ID, galleryID)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
            startForeground(R.id.downloader_notification_id, serviceNotification.build())
        } else {
            startForeground(R.id.downloader_notification_id, serviceNotification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }

        when (intent?.getStringExtra(KEY_COMMAND)) {
            COMMAND_DOWNLOAD -> intent.getIntExtra(KEY_ID, -1).let { if (it > 0)
                download(it, intent.getBooleanExtra(KEY_PRIORITY, false), startId, intent.getIntExtra(KEY_ANCHOR, 0))
            }
            COMMAND_LOAD_WINDOW -> intent.getIntExtra(KEY_ID, -1).let { if (it > 0)
                loadWindow(it, intent.getIntExtra(KEY_ANCHOR, 0), startId)
            }
            COMMAND_REPRIORITIZE -> intent.getIntExtra(KEY_ID, -1).let { if (it > 0)
                reprioritize(it, intent.getIntExtra(KEY_ANCHOR, 0), startId)
            }
            COMMAND_CANCEL -> intent.getIntExtra(KEY_ID, -1).let { if (it > 0) cancel(it, startId) else cancel(startId = startId) }
            COMMAND_DELETE -> intent.getIntExtra(KEY_ID, -1).let { if (it > 0) delete(it, startId) }
        }

        return START_NOT_STICKY
    }

    inner class Binder : android.os.Binder() {
        val service = this@DownloadService
    }

    private val binder = Binder()
    override fun onBind(p0: Intent?) = binder

    override fun onCreate() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
            startForeground(R.id.downloader_notification_id, serviceNotification.build())
        } else {
            startForeground(R.id.downloader_notification_id, serviceNotification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
        interceptors[Tag::class] = interceptor
    }

    override fun onDestroy() {
        interceptors.remove(Tag::class)
    }
}