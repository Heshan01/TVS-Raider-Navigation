package com.heshan.tvsraider

import android.app.Notification
import android.app.Person
import android.content.ComponentName
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat

/** Shares phone display events over the existing connection, using notification access. */
internal class ClusterNotifications(private val listener: MapsListener, private val handler: Handler) {
    companion object {
        const val CALLS = "clusterCalls"
        const val MESSAGES = "clusterMessages"
        const val MUSIC = "clusterMusic"
        private const val REFRESH_MS = 2_000L
        private const val MAX_RING_MS = 90_000L
        private const val MAX_MESSAGE_KEYS = 128
    }

    private val messageTimestamps = LinkedHashMap<String, Long>()
    private var lastTrack: Pair<String, String>? = null
    private var lastBike: BikeService? = null
    private val refresh = object : Runnable {
        override fun run() {
            try {
                refreshDisplay()
            } catch (_: RuntimeException) {
                // A disappearing media session or malformed call alert must not stop navigation.
                lastTrack = null
            }
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    fun start() {
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    fun stop() {
        handler.removeCallbacks(refresh)
        lastTrack = null
        lastBike = null
        messageTimestamps.clear()
    }

    fun messagePosted(event: StatusBarNotification) {
        val bike = BikeService.instance ?: return
        if (!bike.isReady() || !enabled(MESSAGES) || event.packageName == listener.packageName) return
        val notification = event.notification
        if (notification.visibility == Notification.VISIBILITY_SECRET ||
            notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 ||
            notification.category == Notification.CATEGORY_CALL
        ) return

        val message = NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(notification)?.messages?.lastOrNull()
        if (message == null && notification.category != Notification.CATEGORY_MESSAGE) return
        if (message != null && message.person == null) return // Local reply.

        val timestamp = message?.timestamp ?: event.postTime
        if (timestamp <= (messageTimestamps[event.key] ?: Long.MIN_VALUE)) return
        val sender = label(message?.person?.name, "New message")
        if (bike.sendPhoneFrames(TvsProtocol.messageFrame(sender))) {
            messageTimestamps.remove(event.key)
            messageTimestamps[event.key] = timestamp
            if (messageTimestamps.size > MAX_MESSAGE_KEYS) messageTimestamps.remove(messageTimestamps.keys.first())
        }
    }

    fun messageRemoved(event: StatusBarNotification) {
        messageTimestamps.remove(event.key)
    }

    @Suppress("DEPRECATION")
    private fun refreshDisplay() {
        val bike = BikeService.instance?.takeIf { it.isReady() }
        if (bike == null || bike !== lastBike) lastTrack = null
        lastBike = bike
        if (bike == null) return
        if (MapsListener.current != null && MapsListener.mirrorOn(listener)) {
            lastTrack = null
            return
        }

        if (enabled(CALLS)) {
            val call = listener.activeNotifications.orEmpty().firstOrNull(::isRinging)
            if (call != null) {
                val extras = call.notification.extras
                val caller = extras.getParcelable<Person>(Notification.EXTRA_CALL_PERSON)
                val title = caller?.name ?: extras.getCharSequence(Notification.EXTRA_TITLE)
                bike.sendPhoneFrames(TvsProtocol.callerFrame(label(title, "Incoming call")))
                return
            }
        }

        val track = if (enabled(MUSIC)) playingTrack() else null
        if (track == null) lastTrack = null
        else if (track != lastTrack &&
            bike.sendPhoneFrames(*TvsProtocol.musicFrames(track.first, track.second).toTypedArray())
        ) lastTrack = track
    }

    private fun isRinging(event: StatusBarNotification): Boolean {
        val n = event.notification
        if (n.category != Notification.CATEGORY_CALL || n.visibility == Notification.VISIBILITY_SECRET ||
            System.currentTimeMillis() - event.postTime > MAX_RING_MS
        ) return false
        // Legacy dialers can signal ringing via a full-screen intent.
        return when (n.extras.getInt(Notification.EXTRA_CALL_TYPE, Notification.CallStyle.CALL_TYPE_UNKNOWN)) {
            Notification.CallStyle.CALL_TYPE_UNKNOWN -> n.fullScreenIntent != null
            Notification.CallStyle.CALL_TYPE_INCOMING -> true
            else -> false
        }
    }

    private fun playingTrack(): Pair<String, String>? {
        val manager = listener.getSystemService(MediaSessionManager::class.java) ?: return null
        val sessions = try {
            manager.getActiveSessions(ComponentName(listener, MapsListener::class.java))
        } catch (_: SecurityException) {
            return null // Notification access was revoked.
        }
        return sessions.asSequence()
            .filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            .mapNotNull { it.metadata }
            .mapNotNull { metadata ->
                val title = metadata.getText(MediaMetadata.METADATA_KEY_TITLE) ?: metadata.description.title
                if (title.isNullOrBlank()) null
                else label(title, "Now playing") to label(metadata.getText(MediaMetadata.METADATA_KEY_ARTIST), "")
            }
            .firstOrNull()
    }

    private fun enabled(key: String): Boolean = BikeService.prefs(listener).getBoolean(key, false)

    private fun label(value: CharSequence?, fallback: String): String {
        val text = value?.toString()?.trim().orEmpty()
        return if (TvsProtocol.asciiText(text).isEmpty()) fallback else text
    }
}
