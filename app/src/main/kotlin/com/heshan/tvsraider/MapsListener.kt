package com.heshan.tvsraider

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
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
        fun mirrorOn(c: Context): Boolean = BikeService.prefs(c).getBoolean("mirrorNav", true)

        fun hasAccess(c: Context): Boolean =
            c.getSystemService(NotificationManager::class.java)
                ?.isNotificationListenerAccessGranted(ComponentName(c, MapsListener::class.java)) == true

        private fun shortHash(h: String): String = if (h.length > 12) "#" + Integer.toHexString(h.hashCode()) else h

        private fun str(c: CharSequence?): String = c?.toString()?.trim() ?: ""
    }

    private val h = Handler(Looper.getMainLooper())
    private val clusterNotifications = ClusterNotifications(this, h)
    private var pending: TvsProtocol.Nav? = null
    private var activeRouteKey: String? = null
    private var lastSentAt = 0L
    private var lastIcon = ""
    private val flush = Runnable { flushPending() }

    override fun onListenerConnected() {
        BikeService.initLog(this)
        BikeService.log("Notification reader connected")
        recoverActiveRoute()
        clusterNotifications.start()
    }

    override fun onListenerDisconnected() {
        clusterNotifications.stop()
        clearRoute()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        clusterNotifications.stop()
        clearRoute()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (MAPS != sbn.packageName) {
            try {
                clusterNotifications.messagePosted(sbn)
            } catch (_: RuntimeException) {
                BikeService.log("Skipped unreadable phone notification")
            }
            return
        }
        if (!readRoute(sbn) && sbn.key == activeRouteKey && sbn.notification?.let(::isNavigationCandidate) != true) {
            clearRoute()
            recoverActiveRoute(excludedKey = sbn.key)
        }
    }

    private fun recoverActiveRoute(excludedKey: String? = null) {
        val notifications = try {
            activeNotifications.orEmpty()
        } catch (_: SecurityException) {
            return
        }
        notifications.asSequence()
            .filter { it.packageName == MAPS && it.key != excludedKey }
            .sortedByDescending { it.postTime }
            .firstOrNull(::readRoute)
    }

    private fun isNavigationCandidate(n: Notification): Boolean =
        n.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
            (n.category == Notification.CATEGORY_NAVIGATION || n.flags and Notification.FLAG_ONGOING_EVENT != 0)

    private fun readRoute(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return false
        if (!isNavigationCandidate(n)) return false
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
        val newRoute = activeRouteKey == null
        activeRouteKey = sbn.key
        if (n.contentIntent != null || newRoute) tripIntent = n.contentIntent
        if (mirrorOn(this)) BikeService.autoStart(this, if (newRoute) "maps-start" else "maps")
        road = if (text.startsWith("toward ")) text.substring(7) else text
        val em = ETA_PATTERN.matcher(sub)
        eta = if (em.find()) em.group(1)?.trim() ?: "" else ""
        h.removeCallbacks(flush)
        if (nav == current) {
            pending = null
            return true
        }
        pending = nav
        val wait = 1000L - (System.currentTimeMillis() - lastSentAt)
        if (wait <= 0) flushPending() else h.postDelayed(flush, wait)
        return true
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (MAPS != sbn.packageName) {
            clusterNotifications.messageRemoved(sbn)
            return
        }
        if (sbn.key != activeRouteKey) return
        clearRoute()
        recoverActiveRoute(excludedKey = sbn.key)
    }

    private fun clearRoute() {
        val hadRoute = activeRouteKey != null
        h.removeCallbacks(flush)
        pending = null
        activeRouteKey = null
        lastSentAt = 0L
        lastIcon = ""
        MapsParser.reset()
        IconReader.forgetLogged()
        current = null
        lastParsed = ""
        tripIntent = null
        road = ""
        eta = ""
        if (hadRoute) BikeService.log("Google Maps navigation ended")
        BikeService.instance?.stopNav()
    }

    private fun flushPending() {
        val nav = pending
        pending = null
        if (nav == null) return
        val key = nav.toString()
        lastSentAt = System.currentTimeMillis()
        lastParsed = key
        current = nav
        val s = BikeService.instance
        if (!mirrorOn(this)) return
        if (s != null) s.sendNav(nav)
        else BikeService.log("Parsed $key (bike service not running)")
    }
}
