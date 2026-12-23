package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.core.DiagnosticLogger
import com.example.core.DownloadPhase
import com.example.core.YoutubeDlCoreEngine
import com.example.data.AppPreferences
import com.example.data.DownloadEntity
import com.example.data.DownloadRepository
import com.example.data.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var repository: DownloadRepository
    private lateinit var engine: YoutubeDlCoreEngine
    private lateinit var prefs: AppPreferences
    private lateinit var notificationManager: NotificationManager

    private val queueMutex = Mutex()
    private var workerJob: Job? = null

    @Volatile
    private var activeTaskId: String? = null
    @Volatile
    private var activeTaskTitle: String? = null
    @Volatile
    private var activePercent: Float? = null
    @Volatile
    private var activeSpeed: String? = null
    @Volatile
    private var activeEta: String? = null
    @Volatile
    private var pauseRequestedForId: String? = null
    @Volatile
    private var cancelRequestedForId: String? = null
    private var lastNotificationUpdateMs = 0L

    /** Always resolves strings in the user's selected per-app locale on API 24-32 as well as 33+. */
    private fun localizedContext(): Context = ContextCompat.getContextForLanguage(this)

    private fun locString(resId: Int, vararg args: Any): String {
        val ctx = localizedContext()
        return if (args.isEmpty()) ctx.getString(resId) else ctx.getString(resId, *args)
    }

    override fun onCreate() {
        super.onCreate()
        repository = DownloadRepository(applicationContext)
        engine = YoutubeDlCoreEngine.getInstance(applicationContext)
        prefs = AppPreferences(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        createOrUpdateNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_QUEUE
        val taskId = intent?.getStringExtra(EXTRA_TASK_ID)

        when (action) {
            ACTION_START_QUEUE, ACTION_ENQUEUE -> {
                promoteToForeground(buildProgressNotification(locString(R.string.notif_preparing), null, null, null, null))
                ensureQueueWorker()
            }

            ACTION_PAUSE -> {
                if (!taskId.isNullOrBlank()) {
                    handlePause(taskId)
                }
            }

            ACTION_RESUME -> {
                if (!taskId.isNullOrBlank()) {
                    promoteToForeground(buildProgressNotification(locString(R.string.notif_preparing), null, null, null, null))
                    serviceScope.launch {
                        repository.updateStatus(taskId, DownloadStatus.QUEUED, null)
                        ensureQueueWorker()
                    }
                }
            }

            ACTION_CANCEL -> {
                if (!taskId.isNullOrBlank()) {
                    handleCancel(taskId)
                }
            }

            ACTION_RETRY -> {
                if (!taskId.isNullOrBlank()) {
                    promoteToForeground(buildProgressNotification(locString(R.string.notif_preparing), null, null, null, null))
                    serviceScope.launch {
                        repository.updateStatus(taskId, DownloadStatus.QUEUED, null)
                        ensureQueueWorker()
                    }
                }
            }

            ACTION_REFRESH_LOCALE -> {
                createOrUpdateNotificationChannel()
                val currentId = activeTaskId
                val currentTitle = activeTaskTitle
                if (currentId != null && currentTitle != null) {
                    notificationManager.notify(
                        NOTIFICATION_ID,
                        buildProgressNotification(currentTitle, currentId, activePercent, activeSpeed, activeEta)
                    )
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handlePause(taskId: String) {
        if (activeTaskId == taskId) {
            pauseRequestedForId = taskId
            engine.pauseDownloadKeepPartials(taskId)
        }
        serviceScope.launch {
            repository.updateStatus(taskId, DownloadStatus.PAUSED, null)
            if (activeTaskId == null) {
                stopForegroundIfIdle()
            }
        }
    }

    private fun handleCancel(taskId: String) {
        if (activeTaskId == taskId) {
            cancelRequestedForId = taskId
            engine.cancelDownloadAndDeletePartials(taskId)
        } else {
            engine.deleteStagingFolder(taskId)
        }
        serviceScope.launch {
            repository.updateStatus(taskId, DownloadStatus.CANCELLED, null)
            if (activeTaskId == null) {
                stopForegroundIfIdle()
            }
        }
    }

    private fun ensureQueueWorker() {
        serviceScope.launch {
            queueMutex.withLock {
                if (workerJob?.isActive == true) return@withLock
                workerJob = serviceScope.launch {
                    runQueueLoop()
                }
            }
        }
    }

    private suspend fun runQueueLoop() {
        while (true) {
            val nextTask = repository.getNextQueued() ?: break
            processTask(nextTask)
        }
        activeTaskId = null
        activeTaskTitle = null
        activePercent = null
        activeSpeed = null
        activeEta = null
        stopForegroundIfIdle()
    }

    private suspend fun processTask(task: DownloadEntity) {
        if (prefs.settings.value.wifiOnly && !isWifiConnected()) {
            val msg = locString(R.string.wifi_only_blocked)
            DiagnosticLogger.warn(TAG, "Task ${task.id} paused: Wi-Fi only enabled and no Wi-Fi.")
            repository.updateStatus(task.id, DownloadStatus.PAUSED, msg)
            return
        }

        activeTaskId = task.id
        activeTaskTitle = task.title
        activePercent = task.progressPercent
        activeSpeed = null
        activeEta = null
        pauseRequestedForId = null
        cancelRequestedForId = null
        lastNotificationUpdateMs = 0L

        repository.updateProgress(
            id = task.id,
            status = DownloadStatus.RUNNING,
            percent = task.progressPercent,
            speed = null,
            eta = null
        )
        notificationManager.notify(
            NOTIFICATION_ID,
            buildProgressNotification(task.title, task.id, task.progressPercent, null, null)
        )

        val result = engine.downloadAndExport(
            url = task.url,
            title = task.title,
            formatLabel = task.formatLabel,
            formatSelector = task.formatSelector,
            extension = task.extension,
            mimeType = task.mimeType,
            isAudioOnly = task.isAudioOnly,
            taskId = task.id,
            onPhaseChanged = { phase ->
                if (pauseRequestedForId == task.id || cancelRequestedForId == task.id) return@downloadAndExport
                val dbStatus = when (phase) {
                    DownloadPhase.PREPARING, DownloadPhase.DOWNLOADING -> DownloadStatus.RUNNING
                    DownloadPhase.MERGING -> DownloadStatus.MERGING
                    DownloadPhase.EXPORTING -> DownloadStatus.EXPORTING
                }
                val phaseText = when (phase) {
                    DownloadPhase.PREPARING -> locString(R.string.notif_preparing)
                    DownloadPhase.DOWNLOADING -> task.title
                    DownloadPhase.MERGING -> locString(R.string.notif_merging)
                    DownloadPhase.EXPORTING -> locString(R.string.notif_exporting)
                }
                activeTaskTitle = phaseText
                serviceScope.launch {
                    repository.updateStatus(task.id, dbStatus, null)
                }
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildProgressNotification(phaseText, task.id, null, null, null)
                )
            },
            onProgress = { percent, speed, eta ->
                if (pauseRequestedForId == task.id || cancelRequestedForId == task.id) return@downloadAndExport
                activePercent = percent
                activeSpeed = speed
                activeEta = eta
                val now = System.currentTimeMillis()
                if (now - lastNotificationUpdateMs >= 450L) {
                    lastNotificationUpdateMs = now
                    serviceScope.launch {
                        repository.updateProgress(
                            id = task.id,
                            status = DownloadStatus.RUNNING,
                            percent = percent,
                            speed = speed,
                            eta = eta
                        )
                    }
                    notificationManager.notify(
                        NOTIFICATION_ID,
                        buildProgressNotification(task.title, task.id, percent, speed, eta)
                    )
                }
            }
        )

        when {
            cancelRequestedForId == task.id -> {
                repository.updateStatus(task.id, DownloadStatus.CANCELLED, null)
            }
            pauseRequestedForId == task.id -> {
                repository.updateStatus(task.id, DownloadStatus.PAUSED, null)
            }
            else -> {
                result.fold(
                    onSuccess = { exported ->
                        repository.markCompleted(
                            id = task.id,
                            fileName = exported.fileName,
                            contentUri = exported.contentUri.toString(),
                            savedSizeBytes = exported.sizeBytes
                        )
                        postTerminalNotification(
                            id = task.id.hashCode(),
                            text = locString(R.string.notif_completed, exported.fileName)
                        )
                    },
                    onFailure = { error ->
                        if (error is CancellationException) {
                            repository.updateStatus(task.id, DownloadStatus.PAUSED, null)
                        } else {
                            val message = error.message?.take(160) ?: locString(R.string.err_download_failed)
                            repository.updateStatus(task.id, DownloadStatus.FAILED, message)
                            postTerminalNotification(
                                id = task.id.hashCode(),
                                text = locString(R.string.notif_failed, task.title)
                            )
                        }
                    }
                )
            }
        }
        activeTaskId = null
        activeTaskTitle = null
    }

    private fun stopForegroundIfIdle() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteToForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun buildProgressNotification(
        title: String,
        taskId: String?,
        percent: Float?,
        speed: String?,
        eta: String?
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val detailParts = buildList {
            if (percent != null) add(String.format(Locale.US, "%.1f%%", percent))
            if (!speed.isNullOrBlank()) add(speed)
            if (!eta.isNullOrBlank()) add("ETA $eta")
        }
        val contentText = detailParts.joinToString(" • ").ifBlank {
            locString(R.string.notif_preparing)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (percent != null) {
            builder.setProgress(100, percent.toInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }

        if (!taskId.isNullOrBlank()) {
            val pauseIntent = PendingIntent.getService(
                this,
                taskId.hashCode() + 1,
                Intent(this, DownloadService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_TASK_ID, taskId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelIntent = PendingIntent.getService(
                this,
                taskId.hashCode() + 2,
                Intent(this, DownloadService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_TASK_ID, taskId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, locString(R.string.action_pause), pauseIntent)
            builder.addAction(0, locString(R.string.action_cancel), cancelIntent)
        }

        return builder.build()
    }

    private fun postTerminalNotification(id: Int, text: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            id,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(locString(R.string.app_name))
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching { notificationManager.notify(id, notification) }
    }

    private fun createOrUpdateNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                locString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = locString(R.string.notif_channel_desc)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun isWifiConnected(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val CHANNEL_ID = "download_progress_channel"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_START_QUEUE = "bd.mhdownlod.c.action.START_QUEUE"
        const val ACTION_ENQUEUE = "bd.mhdownlod.c.action.ENQUEUE"
        const val ACTION_PAUSE = "bd.mhdownlod.c.action.PAUSE"
        const val ACTION_RESUME = "bd.mhdownlod.c.action.RESUME"
        const val ACTION_CANCEL = "bd.mhdownlod.c.action.CANCEL"
        const val ACTION_RETRY = "bd.mhdownlod.c.action.RETRY"
        const val ACTION_REFRESH_LOCALE = "bd.mhdownlod.c.action.REFRESH_LOCALE"
        const val EXTRA_TASK_ID = "extra_task_id"

        fun sendCommand(context: Context, action: String, taskId: String? = null) {
            val intent = Intent(context, DownloadService::class.java).apply {
                this.action = action
                if (taskId != null) putExtra(EXTRA_TASK_ID, taskId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun refreshLocaleIfRunning(context: Context) {
            runCatching {
                val intent = Intent(context, DownloadService::class.java).apply {
                    action = ACTION_REFRESH_LOCALE
                }
                context.startService(intent)
            }
        }
    }
}
