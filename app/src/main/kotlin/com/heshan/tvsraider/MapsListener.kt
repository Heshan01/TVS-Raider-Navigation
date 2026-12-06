package com.heshan.tvsraider

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.media.AudioManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.regex.Pattern

/**
 * Reads Google Maps ongoing navigation notification and forwards turn-by-turn directions to the bike.
 */
class MapsListener : NotificationListenerService() {
    companion object {
        const val MAPS: String = "com.google.android.apps.maps"

        @Volatile var lastRaw: String = "(no Google Maps notification yet)"
        @Volatile var lastParsed: String = ""
        @Volatile var current: TvsProtocol.Nav? = null
        @Volatile var road: String = ""
        @Volatile var eta: String = ""
        @Volatile var tripIntent: PendingIntent? = null

        private val ETA_PATTERN: Pattern = Pattern.compile("(\\d{1,2}[:.]\\d{2}\\s*(?:[AaPp]\\.?[Mm]\\.?)?)\\s*ETA")
        private var lastKey: String = ""
        private var lastSentAt: Long = 0
        private var lastIcon: String = ""
        private var navActive: Boolean = false
        private var connected = false

        fun mirrorOn(c: Context): Boolean = BikeService.prefs(c).getBoolean("mirrorNav", true)

        fun rebindIfNeeded(context: Context) {
            if (connected) return
            val component = ComponentName(context, MapsListener::class.java)
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.isNotificationListenerAccessGranted(component)) return
            try {
                NotificationListenerService.requestRebind(component)
                BikeService.log("Notification reader: requested Android rebind")
            } catch (e: SecurityException) {
                BikeService.log("Notification reader rebind denied: ${e.message}")
            }
        }

        private fun shortHash(h: String): String = if (h.length > 12) "#" + Integer.toHexString(h.hashCode()) else h

        private fun str(c: CharSequence?): String = c?.toString()?.trim() ?: ""
    }

    private val h = Handler(Looper.getMainLooper())
    private var pending: TvsProtocol.Nav? = null
    private val flush = Runnable { flushPending() }
    private var ringingKey: String? = null
    private var ringDeadline = 0L
    private val ringTimeout = Runnable { clearCaller() }
    private val ringCheck = object : Runnable {
        override fun run() {
            val audio = getSystemService(AudioManager::class.java)
            if (System.currentTimeMillis() < ringDeadline && audio?.mode == AudioManager.MODE_RINGTONE) {
                h.postDelayed(this, 1000)
            } else clearCaller()
        }
    }

    override fun onListenerConnected() {
        connected = true
        BikeService.initLog(this)
        BikeService.log("Notification reader connected")
        val notifications = try {
            activeNotifications.orEmpty()
        } catch (_: SecurityException) {
            return // Access was revoked while Android was binding the listener.
        }
        notifications.asSequence()
            .filter { it.packageName == MAPS }
            .sortedByDescending { it.postTime }
            .firstOrNull(::readNavigation)
    }

    override fun onListenerDisconnected() {
        connected = false
        clearCaller()
        clearRoute()
        rebindIfNeeded(this)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        connected = false
        clearCaller()
        clearRoute()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (MAPS == sbn.packageName) readNavigation(sbn)
        else try {
            readCaller(sbn)
        } catch (_: android.os.BadParcelableException) {
            // Ignore malformed extras from a calling app without interrupting Maps.
        } catch (_: ClassCastException) {
            // Some legacy call notifications use different extra types.
        }
    }

    @Suppress("DEPRECATION")
    private fun readCaller(event: StatusBarNotification) {
        val n = event.notification
        if (n.category != Notification.CATEGORY_CALL || n.visibility == Notification.VISIBILITY_SECRET ||
            !BikeService.prefs(this).getBoolean("callAlert", false)
        ) return
        val extras = n.extras
        val incoming = when (extras.getInt("android.callType", 0)) {
            1 -> true
            0 -> !extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) &&
                (n.fullScreenIntent != null || n.actions.orEmpty().any { action ->
                    val label = action.title?.toString().orEmpty()
                    label.equals("answer", true) || label.equals("accept", true)
                })
            else -> false
        }
        if (!incoming) {
            if (ringingKey == event.key) clearCaller()
            return
        }
        val name = extras.getParcelable<Person>("android.callPerson")?.name
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)
        h.removeCallbacks(ringCheck)
        if (ringingKey != event.key) {
            h.removeCallbacks(ringTimeout)
            ringDeadline = System.currentTimeMillis() + 90_000L
            h.postDelayed(ringTimeout, 90_000L)
        }
        ringingKey = event.key
        BikeService.instance?.showCaller(name?.toString()?.trim().orEmpty().ifEmpty { "Unknown" })
    }

    private fun clearCaller() {
        h.removeCallbacks(ringCheck)
        h.removeCallbacks(ringTimeout)
        ringingKey = null
        BikeService.instance?.showCaller(null)
    }

    private fun readNavigation(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return false
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) == 0) return false
        val e = n.extras
        val title = str(e.getCharSequence(Notification.EXTRA_TITLE))
        val text = str(e.getCharSequence(Notification.EXTRA_TEXT))
        var sub = str(e.getCharSequence(Notification.EXTRA_SUB_TEXT))
        val big = str(e.getCharSequence(Notification.EXTRA_BIG_TEXT))
        val info = str(e.getCharSequence(Notification.EXTRA_INFO_TEXT))
        val summary = str(e.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        if (sub.isEmpty()) sub = if (info.isEmpty()) summary else info

        val icon = IconReader.read(this, n)
        IconReader.logIfNew(icon)
        val iconHash = icon?.hash ?: "none"

        val raw = "title=[$title] text=[$text] sub=[$sub] big=[$big]"
        if (raw != lastRaw || iconHash != lastIcon) {
            lastRaw = raw
            lastIcon = iconHash
            BikeService.log("MAPS $raw icon=" + shortHash(iconHash))
        }

        val nav = MapsParser.parse(title, text, sub, big, icon?.picto ?: -1) ?: return false
        if (n.contentIntent != null) tripIntent = n.contentIntent
        if (mirrorOn(this)) BikeService.autoStart(this, if (navActive) "maps" else "maps-start")
        navActive = true
        road = if (text.startsWith("toward ")) text.substring(7) else text
        val em = ETA_PATTERN.matcher(sub)
        eta = if (em.find()) em.group(1)?.trim() ?: "" else ""
        val key = nav.toString()
        if (key == lastKey) return true

        pending = nav
        h.removeCallbacks(flush)
        val wait = 1000L - (System.currentTimeMillis() - lastSentAt)
        if (wait <= 0) flushPending() else h.postDelayed(flush, wait)
        return true
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && sbn.key == ringingKey) {
            h.removeCallbacks(ringCheck)
            ringCheck.run()
        }
        if (sbn == null || MAPS != sbn.packageName) return
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) == 0) return
        clearRoute()
    }

    private fun clearRoute() {
        h.removeCallbacks(flush)
        pending = null
        val hadRoute = navActive
        lastKey = ""
        lastSentAt = 0
        MapsParser.reset()
        IconReader.forgetLogged()
        navActive = false
        current = null
        tripIntent = null
        road = ""
        eta = ""
        if (hadRoute) {
            BikeService.log("Google Maps navigation ended")
            BikeService.instance?.stopNav()
        }
    }

    private fun flushPending() {
        val nav = pending
        pending = null
        if (nav == null) return
        val key = nav.toString()
        lastKey = key
        lastSentAt = System.currentTimeMillis()
        lastParsed = key
        current = nav
        val s = BikeService.instance
        if (!mirrorOn(this)) return
        if (s != null) s.sendNav(nav)
        else BikeService.log("Parsed $key (bike service not running)")
    }
}
