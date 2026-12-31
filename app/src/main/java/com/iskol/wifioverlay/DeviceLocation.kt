package com.iskol.wifioverlay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Реальное положение телефона (GPS/сеть/fused), а не точка провайдера по IP. */
object DeviceLocation {
    data class Fix(val lat: Double, val lon: Double, val note: String)

    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "devloc").apply { isDaemon = true } }
    private var granted = false

    /** Запоминает положение в записи подключения (в фоне; ждать результат не нужно). */
    fun captureAsync(context: Context, ssid: String, connectedAt: Long) {
        val ctx = context.applicationContext
        pool.execute {
            try {
                val fix = get(ctx) ?: return@execute
                ConnectionEventLog.updateDevLoc(ctx, connectedAt, ssid, fix)
            } catch (_: Throwable) {
            }
        }
    }

    /** Разрешения даём себе через shell (в фоне иначе нужен «Разрешить всегда»). */
    private fun ensurePermissions(ctx: Context) {
        if (granted) return
        granted = true
        val pkg = ctx.packageName
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            RootShell.execAsUid(2000,
                "pm grant $pkg android.permission.ACCESS_FINE_LOCATION; " +
                    "pm grant $pkg android.permission.ACCESS_COARSE_LOCATION; " +
                    "pm grant $pkg android.permission.ACCESS_BACKGROUND_LOCATION")
        }
    }

    fun get(ctx: Context): Fix? {
        ensurePermissions(ctx)
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        try {
            for (p in lm.getProviders(true)) {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            }
            val age = best?.let { System.currentTimeMillis() - it.time } ?: Long.MAX_VALUE
            if (age > 120_000) current(lm)?.let { best = it }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
        best?.let { return fix(it) }
        return fromDumpsys()
    }

    private fun fix(l: Location): Fix {
        val ageMin = (System.currentTimeMillis() - l.time) / 60000
        var note = "${l.provider} ±${l.accuracy.toInt()} м"
        if (ageMin >= 2) note += ", ${if (ageMin >= 120) "${ageMin / 60} ч" else "$ageMin мин"} назад"
        return Fix(l.latitude, l.longitude, note)
    }

    private fun current(lm: LocationManager): Location? {
        if (Build.VERSION.SDK_INT < 30) return null
        val prov = listOf("fused", "gps", "network").firstOrNull { lm.isProviderEnabled(it) } ?: return null
        val latch = CountDownLatch(1)
        var res: Location? = null
        lm.getCurrentLocation(prov, null, Executors.newSingleThreadExecutor()) { l -> res = l; latch.countDown() }
        latch.await(20, TimeUnit.SECONDS)
        return res
    }

    /** Запасной путь: последнее известное положение из `dumpsys location` (под shell, права не нужны). */
    private fun fromDumpsys(): Fix? {
        val out = RootShell.execAsUid(2000, "dumpsys location", 15000)
        val re = Regex("""last location=Location\[(\w+) (-?\d+\.\d+),(-?\d+\.\d+)(?: hAcc=([\d.]+))?""")
        val all = re.findAll(out).toList()
        if (all.isEmpty()) return null
        val m = listOf("gps", "fused", "network", "passive").firstNotNullOfOrNull { p -> all.firstOrNull { it.groupValues[1] == p } } ?: all.first()
        val acc = m.groupValues[4].toDoubleOrNull()?.toInt()
        return Fix(m.groupValues[2].toDouble(), m.groupValues[3].toDouble(),
            m.groupValues[1] + (acc?.let { " ±$it м" } ?: "") + ", из системы")
    }
}
