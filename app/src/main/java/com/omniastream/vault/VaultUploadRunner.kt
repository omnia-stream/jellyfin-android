/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PersistableBundle
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import org.jellyfin.mobile.R
import timber.log.Timber

/**
 * Keeps the app running while [VaultUploads] adds files, and shows the notification. The uploads themselves run in
 * [VaultUploads]; the job or service only holds the process up, mirrors the progress, and cancels the batch if Android
 * stops it. Nothing sensitive goes into the job or the service's intent: only a batch number.
 */
object VaultUploadRunner {
    internal const val EXTRA_BATCH = "batch"
    /**
     * Far from the ids WorkManager (used by upstream for downloads) hands out: it counts up from 0, and a clash would
     * make one job replace the other.
     */
    private const val JOB_ID = 0x7A170A17

    fun start(context: Context, batch: Long, bytes: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && scheduleJob(context, batch, bytes)) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, VaultUploadService::class.java).putExtra(EXTRA_BATCH, batch))
        } catch (e: RuntimeException) {
            // Uploads still run while the app is open; they may stop if the member leaves it.
            Timber.w("Vault upload: couldn't start the background service: %s", e.message)
        }
    }

    /** Android 14+: a user-initiated data transfer job (no 6-hour cap; Google's recommended fit for this). */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun scheduleJob(context: Context, batch: Long, bytes: Long): Boolean = try {
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, VaultUploadJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setEstimatedNetworkBytes(JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), bytes)
            .setExtras(PersistableBundle().apply { putLong(EXTRA_BATCH, batch) })
            .build()
        context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS
    } catch (e: RuntimeException) {
        Timber.w("Vault upload: couldn't schedule the transfer job, using the foreground service: %s", e.message)
        false
    }
}

/** Mirrors the running batch into the notification until batch [batch] ends; then calls [done]. */
private fun CoroutineScope.watch(context: Context, batch: Long?, done: () -> Unit): Job = launch {
    var shown: Pair<Int, Int>? = null
    VaultUploads.state
        .takeWhile { it is VaultUploads.State.Running && (batch == null || it.batch == batch) }
        .collect { s ->
            val up = (s as VaultUploads.State.Running).upload
            val key = up.number to if (up.waiting) -1 else (up.progress * 100).toInt()
            if (key != shown) {
                shown = key
                VaultUploadNotifications.notify(context, VaultUploadNotifications.progress(context, up))
            }
        }
    done()
}

/** Android 14 and newer. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class VaultUploadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val batch = params.extras.getLong(VaultUploadRunner.EXTRA_BATCH)
        val up = (VaultUploads.state.value as? VaultUploads.State.Running)?.upload
        setNotification(params, VaultUploadNotifications.PROGRESS_ID, VaultUploadNotifications.progress(this, up), JOB_END_NOTIFICATION_POLICY_REMOVE)
        watching = scope.watch(this, batch) { jobFinished(params, false) }
        return true
    }

    /** Android stopped the job (the member stopped it in Task Manager, or a system limit): end the batch, no retry. */
    override fun onStopJob(params: JobParameters): Boolean {
        watching?.cancel()
        VaultUploads.cancel(params.extras.getLong(VaultUploadRunner.EXTRA_BATCH))
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Android 8 to 13: a dataSync foreground service. */
class VaultUploadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private var lastStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val up = (VaultUploads.state.value as? VaultUploads.State.Running)?.upload
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, VaultUploadNotifications.PROGRESS_ID, VaultUploadNotifications.progress(this, up), type)
        if (watching?.isActive != true) {
            watching = scope.watch(this, null) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(lastStartId)
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ only (this service is used on 14+ only if the job couldn't be scheduled): stop, no retry. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        VaultUploads.cancel()
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Cancel in the notification: same as Lock for the uploads (stop, remove the unfinished file, wipe the key copy). */
class VaultUploadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        VaultUploads.cancel()
    }
}

/** The notifications never show file names (they appear on the lock screen). */
object VaultUploadNotifications {
    const val PROGRESS_ID = 0x0A17
    private const val FAILED_ID = 0x0A18
    private const val CHANNEL = "omnia_vault_uploads"

    private fun channel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.omnia_vault_upload_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    fun progress(context: Context, up: VaultModel.Upload?): Notification {
        channel(context)
        val cancel = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, VaultUploadCancelReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = when {
            up == null -> context.getString(R.string.omnia_vault_upload_notice_starting)
            up.waiting -> context.getString(R.string.omnia_vault_upload_waiting)
            else -> context.getString(R.string.omnia_vault_upload_notice, up.number, up.total)
        }
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(context.getString(R.string.omnia_vault_title))
            .setContentText(text)
            .setContentIntent(openVault(context))
            .setProgress(100, ((up?.progress ?: 0f) * 100).toInt(), up == null || up.waiting)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(R.string.omnia_vault_upload_cancel), cancel)
            .build()
    }

    /** Posted when a batch ended with a problem while the Vault screen wasn't showing. */
    fun failed(context: Context) {
        channel(context)
        notify(
            context,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(context.getString(R.string.omnia_vault_title))
                .setContentText(context.getString(R.string.omnia_vault_upload_notice_failed))
                .setContentIntent(openVault(context))
                .setAutoCancel(true)
                .build(),
            FAILED_ID,
        )
    }

    fun notify(context: Context, notification: Notification, id: Int = PROGRESS_ID) {
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (e: SecurityException) {
            // The member hasn't allowed notifications: the uploads still run.
        }
    }

    private fun openVault(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, VaultActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
