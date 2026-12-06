package com.heshan.tvsraider

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.Future

class RaiderMaintenance : JobService() {
    companion object {
        const val BACKUP_URI = "dailyBackupUri"
        private const val JOB_ID = 1702
        internal val io = Executors.newSingleThreadExecutor()

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val backup = !BikeService.prefs(context).getString(BACKUP_URI, "").isNullOrEmpty()
            val reminder = RaiderData.nextService(context) != null
            if (!backup && !reminder) scheduler.cancel(JOB_ID)
            else if (scheduler.getPendingJob(JOB_ID) == null) {
                scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, RaiderMaintenance::class.java))
                    .setPeriodic(24 * 60 * 60_000L).setPersisted(true).build())
            }
        }
    }

    private var work: Future<*>? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = io.submit {
            try {
                val prefs = BikeService.prefs(this)
                val destination = prefs.getString(BACKUP_URI, null)
                if (destination != null) {
                    try {
                        RaiderData.backup(this, Uri.parse(destination))
                    } catch (_: Exception) {
                        BikeService.log("Daily backup failed; check the selected file")
                    }
                }
                remindService()
            } catch (_: Exception) {
                BikeService.log("Bike maintenance reminder check failed")
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel(true)
        work = null
        return true
    }

    private fun remindService() {
        val date = RaiderData.nextService(this) ?: return
        val today = LocalDate.now()
        val prefs = BikeService.prefs(this)
        if (today.isBefore(date.minusDays(1)) || prefs.getString("serviceReminderSent", "") == date.toString()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel("maintenance", "Service reminders", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(JOB_ID, Notification.Builder(this, "maintenance")
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle("Raider service reminder")
            .setContentText("Service due $date")
            .setAutoCancel(true).build())
        prefs.edit().putString("serviceReminderSent", date.toString()).apply()
    }
}
