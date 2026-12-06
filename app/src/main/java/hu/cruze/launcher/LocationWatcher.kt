package hu.cruze.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * GNSS-helyzet és -sebesség másodpercenként. A sebességet később a
 * "YouTube csak álló autóban" szabály is ebből veszi.
 */
class LocationWatcher(
    private val ctx: Context,
    private val onChange: (JSONObject) -> Unit,
) {
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private var running = false
    private var last: JSONObject? = null

    private val listener = LocationListener { loc -> publish(loc) }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running || !hasPermission()) return
        val providers = lm.getProviders(true)
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (p in providers) {
                lm.requestLocationUpdates(p, 1000L, 0f, listener, Looper.getMainLooper())
                lm.getLastKnownLocation(p)?.let { if (last == null) publish(it) }
            }
        }
        running = true
    }

    fun stop() {
        if (running) lm.removeUpdates(listener)
        running = false
    }

    fun last(): JSONObject? = last

    fun pushLast() { last?.let(onChange) }

    private fun hasPermission() =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun publish(loc: Location) {
        // A hálózati helyzet ne írja felül a pontosabb, friss GPS-t.
        val prevProvider = last?.optString("provider")
        val prevTime = last?.optLong("time") ?: 0L
        if (loc.provider != LocationManager.GPS_PROVIDER &&
            prevProvider == LocationManager.GPS_PROVIDER &&
            loc.time - prevTime < 10_000
        ) return

        val json = JSONObject()
            .put("lat", loc.latitude)
            .put("lon", loc.longitude)
            .put("accuracy", loc.accuracy.toDouble())
            .put("hasSpeed", loc.hasSpeed())
            .put("speedKmh", if (loc.hasSpeed()) loc.speed * 3.6 else 0.0)
            .put("bearing", if (loc.hasBearing()) loc.bearing.toDouble() else JSONObject.NULL)
            .put("provider", loc.provider ?: "")
            .put("time", loc.time)
        last = json
        onChange(json)
    }
}
