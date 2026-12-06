package com.heshan.tvsraider

import java.util.Locale

/**
 * Turns bike speed + odometer samples into rides.
 */
class RideTracker(private val listener: Listener) {
    data class EngineSample(val rpm: Int, val gear: Int, val mode: Int, val throttle: Int)

    class EngineStats {
        var idleMs = 0L
        var ecoMs = 0L
        var powerMs = 0L
        var rpmMs = 0L
        var totalRpm = 0L
        var peakRpm = 0
        var throttleMs = 0L
        var totalThrottle = 0L
        val gearMs = LongArray(6)

        fun include(other: EngineStats) {
            idleMs += other.idleMs
            ecoMs += other.ecoMs
            powerMs += other.powerMs
            rpmMs += other.rpmMs
            totalRpm += other.totalRpm
            peakRpm = maxOf(peakRpm, other.peakRpm)
            throttleMs += other.throttleMs
            totalThrottle += other.totalThrottle
            gearMs.indices.forEach { gearMs[it] += other.gearMs[it] }
        }

        fun add(sample: EngineSample, speed: Int, duration: Long) {
            peakRpm = maxOf(peakRpm, sample.rpm)
            if (sample.rpm > 0) {
                if (speed == 0) idleMs += duration
                rpmMs += duration
                totalRpm += sample.rpm * duration
            }
            if (speed < MOVING_KMH) return
            if (sample.mode == 0) ecoMs += duration
            if (sample.mode == 1) powerMs += duration
            if (sample.gear in 1..5) gearMs[sample.gear] += duration
            if (sample.throttle in 0..100) {
                throttleMs += duration
                totalThrottle += sample.throttle * duration
            }
        }
    }

    companion object {
        const val MOVING_KMH = 3
        const val END_SILENCE_MS = 2 * 60_000L
        const val END_IDLE_MS = 15 * 60_000L
        const val MAX_STEP_MS = 5_000L
        const val MIN_KM = 0.3

        fun summary(r: Ride): String {
            return String.format(
                Locale.ROOT,
                "%.1f km  ·  %s  ·  avg %.0f  ·  max %d km/h",
                r.km(),
                duration(r.durationMs()),
                r.avgKmh(),
                r.maxKmh
            )
        }

        fun duration(ms: Long): String {
            val min = Math.round(ms / 60_000.0)
            return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
        }
    }

    class Ride {
        var start: Long = 0
        var end: Long = 0
        var odoStart: Int = 0
        var odoEnd: Int = 0
        var maxKmh: Int = 0
        var movingMs: Long = 0
        var speedKm: Double = 0.0
        var avgKmL: Int = 0
        val speedTrace = ArrayList<Int>()
        val engine = EngineStats()

        fun km(): Double {
            val d = odoEnd - odoStart
            return if (d in 1..19999) d / 10.0 else speedKm
        }

        fun durationMs(): Long = Math.max(0, end - start)

        fun avgKmh(): Double = if (movingMs < 10_000) 0.0 else km() / (movingMs / 3_600_000.0)
    }

    interface Listener {
        fun finished(r: Ride)
        fun changed(r: Ride?)
    }

    private var cur: Ride? = null
    private var lastSample: Long = 0
    private var lastMoving: Long = 0
    private var lastKmh: Int = 0
    private var lastTraceAt = 0L
    private var manuallyEnded = false
    private var lastEngine: EngineSample? = null

    fun current(): Ride? = cur

    fun resume(r: Ride, lastMovingAt: Long) {
        cur = r
        lastMoving = lastMovingAt
        lastSample = 0
        lastEngine = null
    }

    fun sample(kmh: Int, odo: Int, now: Long, engine: EngineSample? = null) {
        if (odo <= 0) return
        val moving = kmh >= MOVING_KMH
        if (manuallyEnded) {
            if (!moving) manuallyEnded = false
            return
        }
        val active = cur
        if (active == null) {
            if (!moving) {
                lastSample = now
                lastKmh = kmh
                return
            }
            val newRide = Ride().apply {
                start = now
                odoStart = odo
                odoEnd = odo
            }
            cur = newRide
            lastMoving = now
            lastTraceAt = 0L
        } else if (lastSample > 0) {
            val dt = now - lastSample
            if (dt in 1..MAX_STEP_MS) {
                if (lastKmh >= MOVING_KMH || moving) active.movingMs += dt
                active.speedKm += lastKmh * dt / 3_600_000.0
                lastEngine?.let { active.engine.add(it, lastKmh, dt) }
            }
        }
        val currentRide = cur ?: return
        if (engine != null) currentRide.engine.peakRpm = maxOf(currentRide.engine.peakRpm, engine.rpm)
        if (now - lastTraceAt >= 5000L && currentRide.speedTrace.size < 4320) {
            currentRide.speedTrace.add(kmh)
            lastTraceAt = now
        }
        if (moving) {
            lastMoving = now
            currentRide.end = now
            currentRide.odoEnd = odo
        }
        currentRide.maxKmh = Math.max(currentRide.maxKmh, kmh)
        lastSample = now
        lastKmh = kmh
        lastEngine = engine
        listener.changed(currentRide)
    }

    fun tick(now: Long) {
        if (cur == null) return
        val silent = if (lastSample == 0L) now - lastMoving > END_SILENCE_MS else now - lastSample > END_SILENCE_MS
        val idle = now - lastMoving > END_IDLE_MS
        if (silent || idle) finish()
    }

    fun finish() {
        val r = cur
        cur = null
        lastSample = 0
        lastEngine = null
        if (r == null) return
        if (r.end <= r.start) r.end = r.start
        if (r.km() >= MIN_KM) listener.finished(r)
        else listener.changed(null)
    }

    fun finishManually() {
        if (cur == null) return
        manuallyEnded = true
        finish()
    }
}
