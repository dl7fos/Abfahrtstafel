package de.merkst.abfahrt

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import kotlin.math.max

/** Eine Haltestelle mit der Lage aller ihrer Steige. */
class Stelle(val halt: Halt, val punkte: List<Pair<Double, Double>>) { fun meter(o: Ort) = punkte.minOf { Quelle.meter(o.lat, o.lon, it.first, it.second) } }

/** Ein Standort. [genau] ist der Umkreis in Metern, [tempo] sind Meter je Sekunde, null heißt unbekannt. */
class Ort(val lat: Double, val lon: Double, val genau: Float, val tempo: Float? = null)

/**
 * Entscheidet, welche Tafel beim Start mit der Abfahrtstafel zu sehen ist. Hier steht nur die Logik, ohne Android.
 *
 * Beim Start gewinnt die nächste Haltestelle. Kommen mehrere fast gleich nah infrage, gewinnt ein Favorit, bei mehreren der weiter oben stehende.
 * Danach wechselt die Tafel erst, wenn das Handy steht oder langsam ist, eine andere Haltestelle erreicht und deutlich näher ist als die bisherige. Sonst würde ein springender Standort die Tafel zappeln lassen.
 */
class Wache(private val uhr: () -> Long = { android.os.SystemClock.elapsedRealtime() }, private val favoriten: () -> List<Halt>) {
    private var fuhr: Long? = null
    /** Zuletzt schneller als zu Fuß unterwegs, also wohl in Bus oder Bahn. */
    private fun imFahrzeug() = fuhr.let { it != null && uhr() - it < 180_000 }
    var aktuell: Halt? = null; private set
    /** Beim letzten Entscheid lagen mehrere Haltestellen fast gleich nah, und kein Favorit war darunter. */
    var unsicher = false; private set
    private var stellen = emptyList<Stelle>()
    private var gefragt: Ort? = null

    /** Die Abfrage reicht gut einen Kilometer weit. Erst nach 400 Metern lohnt eine neue, das schont den freien Dienst. */
    fun fragen(o: Ort) = gefragt.let { it == null || Quelle.meter(it.lat, it.lon, o.lat, o.lon) > 400 }
    /** Schon während der Fahrt nachladen, damit die Haltestellen beim Halten bereitliegen. Im schnellen Zug lohnt das nicht. */
    fun vorausfragen(o: Ort) = fragen(o) && (o.tempo ?: 0f) < SCHNELL
    fun merken(o: Ort, l: List<Stelle>) { gefragt = o; stellen = l }
    fun faehrt(o: Ort): Boolean { val ja = (o.tempo ?: 0f) > FAHRT; if (ja) fuhr = uhr(); return ja }

    /** Der erste Entscheid. Null heißt: In der Nähe ist nichts. */
    fun erste(o: Ort): Halt? { val h = waehlen(o, WEIT)?.halt; aktuell = h; return h }

    /** Liefert die neue Haltestelle, wenn die Tafel wechseln soll, sonst null. */
    fun weiter(o: Ort): Halt? {
        if (faehrt(o) || o.genau > UNGENAU) return null
        // Zu Fuß zählt nur, wer an der Haltestelle stehen bleibt. Im Bus genügt, dass er dort hält
        val bus = imFahrzeug(); if (!bus && (o.tempo ?: 0f) > STEHT) return null
        val neu = waehlen(o, if (bus) ERREICHT + o.genau.toInt().coerceAtMost(40) else ZU_FUSS + o.genau.toInt().coerceAtMost(20), nurSehen = true) ?: return null
        val alt = aktuell; if (alt != null) {
            if (neu.halt.schluessel == alt.schluessel && neu.halt.name == alt.name) return null
            val bisher = stellen.firstOrNull { it.halt.id == alt.id || it.halt.name == alt.name }
            val spielraum = max(NAH, o.genau.toInt().coerceAtMost(60)) + if (favoriten().any { it.schluessel == alt.schluessel }) 30 else 0
            if (bisher != null && bisher.meter(o) <= stellen.minOf { it.meter(o) } + spielraum) return null
        }
        waehlen(o, WEIT); aktuell = neu.halt; return neu.halt
    }

    private fun waehlen(o: Ort, umkreis: Int, nurSehen: Boolean = false): Stelle? {
        val l = stellen.map { it to it.meter(o) }.sortedBy { it.second }; val erste = l.firstOrNull()?.takeIf { it.second <= umkreis } ?: return null
        val knapp = l.filter { it.second <= erste.second + NAH }.map { it.first }
        val f = favoriten().firstNotNullOfOrNull { f -> knapp.firstOrNull { it.halt.schluessel == f.schluessel || (it.halt.name == f.name && Quelle.meter(it.halt.lat, it.halt.lon, f.lat, f.lon) < 500) } }
        if (!nurSehen) unsicher = f == null && knapp.size > 1
        return f ?: erste.first
    }

    companion object {
        /** So viele Meter gelten noch als gleich nah. */
        const val NAH = 40
        /** Ab dieser Nähe ist eine Haltestelle erreicht, dazu kommt die Ungenauigkeit des Standorts. */
        const val ERREICHT = 40
        const val ZU_FUSS = 20
        /** Langsamer als das gilt als Stehen. Ganz auf null geht die Messung selten. */
        const val STEHT = 0.7f
        /** Weiter weg nützt eine Tafel nichts mehr. */
        const val WEIT = 1000
        /** Schneller als zügiges Gehen, in Metern je Sekunde. */
        const val FAHRT = 2.5f
        /** Etwa 90 Kilometer je Stunde. */
        const val SCHNELL = 25f
        const val UNGENAU = 150f
    }
}

/** Laufender Standort, nur solange die Seite zu sehen ist. */
class Ortung(private val c: Context, private val melden: (Ort) -> Unit) {
    private val lm = c.getSystemService(LocationManager::class.java)
    private var letzter: Location? = null
    /** Der letzte Standort, sofern er höchstens [ms] Millisekunden alt ist. */
    fun jetzt(ms: Long): Ort? = letzter?.takeIf { android.os.SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000 <= ms }?.let { Ort(it.latitude, it.longitude, if (it.hasAccuracy()) it.accuracy else 1000f) }
    private var tempo: Pair<Float, Long>? = null
    private val hoerer = object : LocationListenerCompat {
        override fun onLocationChanged(l: Location) = neu(l)
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
        @Deprecated("Deprecated in Java") override fun onStatusChanged(p: String, s: Int, b: Bundle?) {}
    }

    /** Liefert false, wenn der Standort in Android ausgeschaltet ist. */
    @SuppressLint("MissingPermission") fun an(): Boolean {
        aus(); letzter = null; tempo = null
        val q = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { try { it in lm.allProviders && lm.isProviderEnabled(it) } catch (e: IllegalArgumentException) { false } }
        val w = LocationRequestCompat.Builder(2000).setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY).setMinUpdateIntervalMillis(1000).build()
        return q.count { try { LocationManagerCompat.requestLocationUpdates(lm, it, w, ContextCompat.getMainExecutor(c), hoerer); true } catch (e: SecurityException) { false } } > 0
    }
    fun aus() = try { LocationManagerCompat.removeUpdates(lm, hoerer) } catch (e: SecurityException) { }

    private fun neu(l: Location) {
        val t = l.elapsedRealtimeNanos / 1_000_000; val genau = if (l.hasAccuracy()) l.accuracy else 1000f; val v = letzter
        // Mehrere Quellen melden durcheinander: Eine deutlich ungenauere zählt nicht, solange eine bessere frisch ist
        if (v != null) { val alt = t - v.elapsedRealtimeNanos / 1_000_000; if (alt < 0 || (alt < 10_000 && genau > 2 * max(v.accuracy, 10f))) return }
        val eben = tempo?.takeIf { t - it.second < 10_000 }?.first
        val s = if (l.hasSpeed()) l.speed else eben ?: v?.let { val sek = (t - v.elapsedRealtimeNanos / 1_000_000) / 1000f; val m = v.distanceTo(l); if (sek >= 1.5f && sek < 60 && m > v.accuracy + genau) m / sek else null }
        if (l.hasSpeed()) tempo = l.speed to t
        letzter = l; c.app.ort = l; melden(Ort(l.latitude, l.longitude, genau, s))
    }
}
