package de.merkst.abfahrt

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Verkehrsmittel, wie Menschen sie unterscheiden, mit den Kennungen der Schnittstelle. */
enum class Mittel(val deutsch: String, vararg val kennungen: String) {
    FERN("Fernzüge", "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL"),
    REGIO("Regionalzüge", "REGIONAL_FAST_RAIL", "REGIONAL_RAIL"),
    SBAHN("S-Bahn", "SUBURBAN"), UBAHN("U-Bahn", "SUBWAY"), TRAM("Straßenbahn", "TRAM"),
    BUS("Bus", "BUS"), RUFBUS("Rufbus und Anruftaxi", "ODM"), FERNBUS("Fernbus", "COACH"), FAEHRE("Fähre", "FERRY"),
    SONST("Seilbahn und Sonstiges", "FUNICULAR", "AERIAL_LIFT", "CABLE_CAR", "OTHER");
    val text get() = tr(deutsch)
    companion object { fun von(kennung: String) = entries.firstOrNull { kennung in it.kennungen } ?: SONST }
}

data class Halt(val id: String, val name: String, val lat: Double, val lon: Double, val mittel: Set<Mittel> = emptySet(), val ort: String = "", val land: String = "") {
    /** Gleich für alle Steige einer Haltestelle: Kennungen wie „de:06534:10442:2:2“ enden dafür nach der dritten Zahlengruppe. */
    val schluessel get() = Regex("^.*?[a-z]{2}:\\d+:\\d+(?=:|$)").find(id)?.value ?: id
    fun json(): JSONObject = JSONObject().put("id", id).put("name", name).put("lat", lat).put("lon", lon).put("mittel", JSONArray(mittel.map { it.name })).put("ort", ort)
    companion object {
        fun aus(o: JSONObject) = Halt(o.getString("id"), o.getString("name"), o.getDouble("lat"), o.getDouble("lon"), o.optJSONArray("mittel").texte().mapNotNull { n -> Mittel.entries.firstOrNull { it.name == n } }.toSet(), o.optString("ort"))
    }
}

/** Zeiten an einem Halt. [ist] weicht nur mit Echtzeitdaten von [plan] ab. */
data class Zeit(val plan: Instant, val ist: Instant, val zone: ZoneId) {
    /** Verspätung in Minuten, negativ bei zu früher Abfahrt. */
    val spaet get() = Duration.between(plan, ist).toMinutes().toInt()
    fun uhr(z: Instant = ist): String = UHR.withZone(zone).format(z)
    private companion object { val UHR: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.GERMANY) }
}

data class Abfahrt(val fahrt: String, val linie: String, val ziel: String, val mittel: Mittel, val zeit: Zeit, val gleis: String?, val planGleis: String?, val echtzeit: Boolean, val ausfall: Boolean, val hinweise: List<String>, val von: String = "")
/**
 * Die beiden Filter der Tafel. Werte sind kurze Kennungen: bei Linien der Name, bei Gleisen „g4“, bei Bus und Tram „s4“, denn Steig 4 ist nicht Gleis 4.
 */
enum class Art {
    LINIE {
        /** Fernzüge haben je Fahrt eine eigene Nummer, „ICE 1577“ zählt deshalb als ICE. */
        override fun werte(a: Abfahrt) = setOf(if (a.mittel == Mittel.FERN) a.linie.replace(Regex("^([A-Z]+) \\d+$"), "$1") else a.linie)
        override fun text(w: String) = if (w[0].isDigit()) tr("Linie {0}", w) else w
        override fun ordnen(l: Collection<String>) = l.distinct().sortedWith(compareBy({ it[0].isDigit() }, { it.takeWhile { c -> !c.isDigit() } }, { zahl(it) }, { it }))
    },
    GLEIS {
        /** Das aktuelle und das geplante Gleis: Wer auf Gleis 4 wartet, soll auch den Zug sehen, der heute auf Gleis 5 fährt. Abschnitte wie „4 A-C“ gehören zum selben Gleis. */
        override fun werte(a: Abfahrt) = listOfNotNull(a.gleis, a.planGleis).map { (if (a.mittel in SCHIENE) "g" else "s") + it.trim().replace(Regex("(?<=\\d) [A-Z]([-, ]+[A-Z])*$"), "") }.toSet().ifEmpty { setOf(OHNE) }
        override fun text(w: String) = if (w == OHNE) tr("Gleis unbekannt") else if (w[0] == 'g') tr("Gleis {0}", w.drop(1)) else tr("Steig {0}", w.drop(1))
        override fun ordnen(l: Collection<String>) = l.distinct().sortedWith(compareBy({ it == OHNE }, { it.takeWhile { c -> !c.isDigit() } }, { zahl(it) }, { it }))
    };
    abstract fun werte(a: Abfahrt): Set<String>
    abstract fun text(w: String): String
    abstract fun ordnen(l: Collection<String>): List<String>
    protected fun zahl(t: String) = Regex("\\d+").find(t)?.value?.toLongOrNull() ?: -1
    companion object {
        /** Steht für alle Fahrten, zu denen der Betreiber kein Gleis nennt. */
        const val OHNE = "-"
        val SCHIENE = setOf(Mittel.FERN, Mittel.REGIO, Mittel.SBAHN, Mittel.UBAHN)
    }
}
/** Mit [nur] erscheint allein, was in [werte] steht, sonst alles außer diesen Werten. So bleiben beim Aussortieren neue Linien und Gleise sichtbar. */
data class Filter(val nur: Boolean, val werte: Set<String>) {
    val aktiv get() = werte.isNotEmpty()
    fun zeigt(w: Set<String>) = !aktiv || if (nur) w.any { it in werte } else !werte.containsAll(w)
    fun text(): String = JSONObject().put("nur", nur).put("werte", JSONArray(werte.toList())).toString()
    /** Verkehrsmittel, die bei dieser Gleiswahl keine Rolle spielen und nicht abgefragt werden müssen. */
    fun unnoetig(): Set<Mittel> = if (!nur) emptySet() else (werte - Art.OHNE).map { it[0] }.toSet().let { if (it.size != 1) emptySet() else if (it.single() == 'g') Mittel.entries.toSet() - Art.SCHIENE else Art.SCHIENE }
    companion object {
        val ALLES = Filter(false, emptySet())
        fun aus(t: String?) = if (t == null) ALLES else JSONObject(t).let { Filter(it.getBoolean("nur"), it.optJSONArray("werte").texte().toSet()) }
    }
}
data class Tafel(val name: String, val abfahrten: List<Abfahrt>, val weiter: String?)
data class Station(val halt: Halt, val an: Zeit?, val ab: Zeit?, val gleis: String?, val planGleis: String?, val ausfall: Boolean)
data class Fahrt(val mittel: Mittel, val linie: String, val ziel: String, val betreiber: String, val echtzeit: Boolean, val stationen: List<Station>, val hinweise: List<String>)

private fun JSONArray?.texte(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
private fun JSONArray?.objekte(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
private fun JSONObject.text(k: String): String? = if (isNull(k)) null else optString(k).ifBlank { null }

/** Hannover liefert Gleise wie „#3/SB“. */
private fun String.ohneRaute() = removePrefix("#").substringBefore("/")

/**
 * Fahrpläne und Echtzeit von Transitous, einem freien Gemeinschaftsprojekt mit den offenen Daten der Verkehrsunternehmen.
 * Regeln: https://transitous.org/api/ . Quelloffen, nicht kommerziell, sparsam abfragen, Kennung mit Kontakt senden, Quellen nennen.
 */
object Quelle {
    var basis = "https://api.transitous.org" // im Test ein lokaler Server
    private val KENNUNG = "Abfahrtstafel/${BuildConfig.VERSION_NAME} (Android; https://merkst.de; apps@merkst.de)"

    private suspend fun holen(pfad: String, vararg a: Pair<String, String?>): String = withContext(Dispatchers.IO) {
        val v = URL(basis + pfad + a.filter { it.second != null }.joinToString("&", "?") { (k, w) -> "$k=" + URLEncoder.encode(w, "UTF-8") }).openConnection() as HttpURLConnection
        v.connectTimeout = 8000; v.readTimeout = 20000; v.setRequestProperty("User-Agent", KENNUNG)
        try {
            if (v.responseCode in setOf(400, 404, 422)) throw Unbekannt(v.responseCode) else if (v.responseCode != 200) throw IOException("Status ${v.responseCode}")
            v.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        } finally { v.disconnect() }
    }
    private inline fun <T> deuten(f: () -> T): T = try { f() } catch (e: JSONException) { throw IOException("Unlesbare Antwort", e) }

    /** Die [n] nächsten Haltestellen. Das Suchgebiet wächst, bis genug gefunden sind, damit es auch auf dem Land klappt. Der Standort geht nur auf etwa 100 Meter gerundet hinaus, die Entfernung rechnet das Gerät. */
    suspend fun umgebung(lat: Double, lon: Double, n: Int = 10): List<Pair<Halt, Int>> {
        val la = (lat * 1000).roundToInt() / 1000.0; val lo = (lon * 1000).roundToInt() / 1000.0
        var l = emptyList<Pair<Halt, Int>>()
        for (km in listOf(0.8, 2.5, 7.0, 18.0)) {
            val dy = km / 111.0; val dx = dy / cos(Math.toRadians(la)).coerceAtLeast(0.1)
            val t = holen("/api/v1/map/stops", "min" to "${la - dy},${lo - dx}", "max" to "${la + dy},${lo + dx}", "language" to Sprache.kurz)
            l = deuten { haltestellen(JSONArray(t), lat, lon) }.filter { it.second <= km * 1000 }
            if (l.size >= n) break
        }
        return l.take(n)
    }
    /** Alle Haltestellen im Umkreis von gut einem Kilometer, mit einer einzigen Anfrage. Auch hier geht der Standort nur gerundet hinaus. */
    suspend fun stellen(lat: Double, lon: Double): List<Stelle> {
        val la = (lat * 1000).roundToInt() / 1000.0; val lo = (lon * 1000).roundToInt() / 1000.0; val dy = 1.2 / 111.0; val dx = dy / cos(Math.toRadians(la)).coerceAtLeast(0.1)
        val t = holen("/api/v1/map/stops", "min" to "${la - dy},${lo - dx}", "max" to "${la + dy},${lo + dx}", "language" to Sprache.kurz)
        return deuten { zusammen(JSONArray(t)) }
    }
    /** Fasst die Steige einer Haltestelle zusammen und sortiert nach Entfernung. */
    fun haltestellen(a: JSONArray, lat: Double, lon: Double): List<Pair<Halt, Int>> = Ort(lat, lon, 0f).let { o -> zusammen(a).map { it.halt to it.meter(o) }.sortedBy { it.second } }
    private fun zusammen(a: JSONArray): List<Stelle> = a.objekte().groupBy { einheitlich(it.getString("name")) }.map { (_, g) ->
        val alle = g.flatMap { o -> o.optJSONArray("modes").texte().map(Mittel::von) }.toSet()
        // Die kürzeste Kennung gehört meist zur ganzen Haltestelle statt zu einem Steig
        val o = g.sortedBy { it.getString("stopId").length }.maxBy { it.optJSONArray("modes")?.length() ?: 0 }
        Stelle(Halt(o.getString("stopId"), o.getString("name"), o.getDouble("lat"), o.getDouble("lon"), alle), g.map { it.getDouble("lat") to it.getDouble("lon") })
    }

    /** „S+U Berlin Hauptbahnhof“, „Berlin Hbf“ und „Berlin Hbf (tief)“ sind dieselbe Haltestelle. */
    private fun einheitlich(n: String) = n.lowercase().replace(Regex("^(s\\+u|s|u) |\\(tief\\)"), "").replace(Regex("\\bhbf\\b"), "hauptbahnhof").trim()

    fun meter(a: Double, b: Double, c: Double, d: Double): Int {
        val x = sin(Math.toRadians(c - a) / 2).pow(2) + cos(Math.toRadians(a)) * cos(Math.toRadians(c)) * sin(Math.toRadians(d - b) / 2).pow(2)
        return (12_742_000 * asin(sqrt(x))).roundToInt()
    }

    /** [laender] sind Länderkürzel oder leer für alle. */
    suspend fun suchen(text: String, laender: Set<String>, nahe: Pair<Double, Double>?): List<Halt> {
        val t = holen("/api/v1/geocode", "text" to text, "type" to "STOP", "language" to Sprache.kurz, "place" to nahe?.let { "%.2f,%.2f".format(Locale.US, it.first, it.second) }, "placeBias" to if (nahe == null) null else "2")
        return deuten { treffer(JSONArray(t)) }.filter { laender.isEmpty() || it.land in laender }
    }
    fun treffer(a: JSONArray): List<Halt> = a.objekte().map { o ->
        val name = o.getString("name"); val ort = o.optJSONArray("areas").objekte().firstOrNull { it.optBoolean("default") }?.optString("name").orEmpty()
        Halt(o.getString("id"), name, o.getDouble("lat"), o.getDouble("lon"), o.optJSONArray("modes").texte().map(Mittel::von).toSet(), if (name.contains(ort, true)) "" else ort, o.optString("country"))
    }.distinctBy { it.name to it.ort }

    /** Ändert ein Verkehrsverbund seine Kennungen, findet [abfahrten] einen gemerkten Halt über Name und Lage wieder. */
    suspend fun abfahrten(h: Halt, aus: Set<Mittel>, weiter: String? = null, n: Int = 30, ankunft: Boolean = false): Tafel = try { abfahrten(h.id, aus, weiter, n, ankunft) } catch (e: Unbekannt) {
        val neu = suchen(h.name, emptySet(), h.lat to h.lon).firstOrNull { meter(h.lat, h.lon, it.lat, it.lon) < 500 } ?: throw e
        abfahrten(neu.id, aus, weiter, n, ankunft)
    }
    private class Unbekannt(code: Int) : IOException("Status $code")
    private suspend fun abfahrten(halt: String, aus: Set<Mittel>, weiter: String?, n: Int, ankunft: Boolean): Tafel {
        val an = Mittel.entries - aus
        if (an.isEmpty()) return Tafel("", emptyList(), null)
        val t = holen("/api/v6/stoptimes", "stopId" to halt, "n" to "$n", "language" to Sprache.kurz, "pageCursor" to weiter,
            "arriveBy" to if (ankunft) "true" else null, "direction" to if (ankunft && weiter == null) "LATER" else null, "mode" to if (aus.isEmpty()) null else an.flatMap { it.kennungen.toList() }.joinToString(","))
        return deuten { tafel(JSONObject(t), ankunft) }
    }
    fun tafel(o: JSONObject, ankunft: Boolean = false) = Tafel(o.optJSONObject("place")?.optString("name").orEmpty(), o.getJSONArray("stopTimes").objekte().mapNotNull { s ->
        val p = s.getJSONObject("place"); val z = zeit(p, if (ankunft) "rrival" else "eparture") ?: return@mapNotNull null
        Abfahrt(s.getString("tripId"), linie(s), s.optString("headsign"), Mittel.von(s.getString("mode")), z, (p.text("track") ?: p.text("scheduledTrack"))?.ohneRaute(), p.text("scheduledTrack")?.ohneRaute(), s.optBoolean("realTime"),
            s.optBoolean("cancelled") || s.optBoolean("tripCancelled") || p.optBoolean("cancelled"), hinweise(p, s), s.optJSONObject("tripFrom")?.optString("name").orEmpty())
    }, o.text("nextPageCursor"))

    suspend fun fahrt(id: String): Fahrt { val t = holen("/api/v6/trip", "tripId" to id, "language" to Sprache.kurz); return deuten { fahrt(JSONObject(t)) } }
    fun fahrt(o: JSONObject): Fahrt {
        val teile = o.getJSONArray("legs").objekte().filter { it.has("tripId") }.ifEmpty { throw IOException("Fahrt ohne Halte") }
        val s = teile.flatMapIndexed { i, l -> (if (i == 0) listOf(l.getJSONObject("from")) else emptyList()) + l.optJSONArray("intermediateStops").objekte() + l.getJSONObject("to") }
        val f = teile[0]
        return Fahrt(Mittel.von(f.getString("mode")), linie(f), f.optString("headsign"), f.optString("agencyName"), f.optBoolean("realTime"), s.map { p ->
            Station(Halt(p.optString("stopId"), p.getString("name"), p.getDouble("lat"), p.getDouble("lon")),
                zeit(p, "rrival"), zeit(p, "eparture"), (p.text("track") ?: p.text("scheduledTrack"))?.ohneRaute(), p.text("scheduledTrack")?.ohneRaute(), p.optBoolean("cancelled") || f.optBoolean("cancelled"))
        }, teile.flatMap { hinweise(it) }.distinct())
    }

    /** "RB41 (24711)" wird zu "RB41", "ICE 1576" bleibt. */
    private fun linie(o: JSONObject) = (o.text("displayName") ?: o.text("routeShortName") ?: o.text("routeLongName") ?: "").replace(Regex("\\s*\\(\\d+\\)$"), "").ifEmpty { Mittel.von(o.getString("mode")).text }
    private fun zeit(p: JSONObject, art: String): Zeit? {
        val g = if (art == "eparture") "d" else "a"; val gross = g.uppercase()
        val ist = p.text(g + art)?.let(Instant::parse); val plan = p.text("scheduled$gross$art")?.let(Instant::parse)
        return if (ist == null && plan == null) null else Zeit(plan ?: ist!!, ist ?: plan!!, try { ZoneId.of(p.optString("tz", "Europe/Berlin")) } catch (e: java.time.DateTimeException) { ZoneId.of("Europe/Berlin") })
    }
    private fun hinweise(vararg o: JSONObject): List<String> = o.flatMap { it.optJSONArray("alerts").objekte() }.mapNotNull { it.text("headerText") }.map { androidx.core.text.HtmlCompat.fromHtml(it, 0).toString().trim() }.distinct()
}

/** Anzeige und Vorlesetext, getrennt vom Aufbau der Seiten. */
object Worte {
    private fun minuten(n: Int) = if (n == 1) tr("1 Minute") else tr("{0} Minuten", n)
    /** Steht schon „Steig“ oder ein Buchstabe im Namen, passt „Gleis“ nicht. */
    fun gleis(g: String, m: Mittel) = if (m in Art.SCHIENE) tr("Gleis {0}", g) else tr("Steig {0}", g)
    /** „Nur Gleis 4“, „Ohne Linie 7“ oder bei mehr als zwei Einträgen die Anzahl */
    fun filter(a: Art, f: Filter): String {
        val t = a.ordnen(f.werte).joinToString(", ") { a.text(it) }; val n = f.werte.size
        return if (n < 3) (if (f.nur) tr("Nur {0}", t) else tr("Ohne {0}", t)) else if (a == Art.LINIE) (if (f.nur) tr("Nur {0} Linien", n) else tr("Ohne {0} Linien", n)) else (if (f.nur) tr("Nur {0} Gleise", n) else tr("Ohne {0} Gleise", n))
    }
    fun filter(m: Map<Art, Filter>) = m.filter { it.value.aktiv }.map { filter(it.key, it.value) }.joinToString(", ")
    /** Kurz für das Auge: „+3“, „pünktlich“ oder nichts, wenn keine Echtzeit vorliegt. */
    fun lage(z: Zeit, echtzeit: Boolean, ausfall: Boolean) = when { ausfall -> tr("fällt aus"); z.spaet > 0 -> "+${z.spaet}"; z.spaet < 0 -> "${z.spaet}"; echtzeit -> tr("pünktlich"); else -> "" }
    fun lageLang(z: Zeit, echtzeit: Boolean, ausfall: Boolean) = when { ausfall -> tr("fällt aus"); z.spaet > 0 -> tr("{0} später, geplant {1}", minuten(z.spaet), z.uhr(z.plan)); z.spaet < 0 -> tr("{0} früher, geplant {1}", minuten(-z.spaet), z.uhr(z.plan)); echtzeit -> tr("pünktlich"); else -> "" }
    /** Tag, falls die Fahrt nicht heute ist: in Worten, wenn es einer der Nachbartage ist, sonst als Wochentag, ab einer Woche mit Datum. */
    fun tag(z: Zeit, heute: LocalDate = LocalDate.now(z.zone)): String = z.ist.atZone(z.zone).toLocalDate().let { d -> when (d) {
        heute -> ""; heute.plusDays(1) -> tr("morgen"); heute.plusDays(2) -> tr("übermorgen"); heute.minusDays(1) -> tr("gestern")
        // Innerhalb einer Woche ist der Wochentag eindeutig
        in heute..heute.plusDays(6) -> DateTimeFormatter.ofPattern("EEEE", Sprache.ort).format(d)
        else -> DateTimeFormatter.ofPattern(if (Sprache.englisch) "EEEE, d MMM" else "EEEE, dd.MM.", Sprache.ort).format(d)
    } }

    /** Minuten bis [z], gerechnet wie beim Blick auf die Uhr, also in vollen Minuten. */
    fun bis(z: Zeit, jetzt: Instant): Long = Duration.between(jetzt.truncatedTo(ChronoUnit.MINUTES), z.ist.truncatedTo(ChronoUnit.MINUTES)).toMinutes()
    /** Uhrzeit, davor der Tag und bis 90 Minuten im Voraus dahinter die Restzeit. Steht eine Restzeit da, ist der Tag überflüssig, auch kurz vor Mitternacht. */
    fun wann(z: Zeit, kurz: Boolean, jetzt: Instant): String {
        val m = bis(z, jetzt)
        if (m !in RESTZEIT) return listOf(tag(z, jetzt.atZone(z.zone).toLocalDate()), z.uhr()).filter { it.isNotEmpty() }.joinToString(if (kurz) "  " else ", ")
        val rest = if (m == 0L) tr("jetzt") else if (kurz) tr("in {0} Min.", m) else tr("in {0}", minuten(m.toInt()))
        return z.uhr() + (if (kurz) "  " else ", ") + rest
    }
    private val RESTZEIT = 0L..90L
    private fun steig(a: Abfahrt) = a.gleis?.let { g -> gleis(g, a.mittel).let { if (a.planGleis != null && a.planGleis != g) tr("{0} statt {1}", it, a.planGleis) else it } }
    fun zeile1(a: Abfahrt, jetzt: Instant = Instant.now()) = listOfNotNull(wann(a.zeit, true, jetzt), lage(a.zeit, a.echtzeit, a.ausfall).ifEmpty { null }, steig(a)).joinToString("  ")
    /** Für die Zwischenablage ohne Restzeit, sie wäre beim Lesen überholt. */
    fun zeile1Kopie(a: Abfahrt) = listOfNotNull(tag(a.zeit).ifEmpty { null }, a.zeit.uhr(), lage(a.zeit, a.echtzeit, a.ausfall).ifEmpty { null }, steig(a)).joinToString("  ")
    fun zeile2(a: Abfahrt, ankunft: Boolean = false) = if (!ankunft) "${a.linie}  ${a.ziel}" else if (a.von.isEmpty()) a.linie else tr("{0}  aus {1}", a.linie, a.von)
    fun gesprochen(a: Abfahrt, ankunft: Boolean = false, jetzt: Instant = Instant.now()) = listOfNotNull(wann(a.zeit, false, jetzt), steig(a), if (!ankunft) tr("{0} nach {1}", a.linie, a.ziel) else if (a.von.isEmpty()) a.linie else tr("{0} aus {1}", a.linie, a.von),
        lageLang(a.zeit, a.echtzeit, a.ausfall).ifEmpty { null }, a.hinweise.takeIf { it.isNotEmpty() }?.let { tr("Hinweis: {0}", it.joinToString(". ")) }).joinToString(", ")

    fun halt1(s: Station, m: Mittel, echtzeit: Boolean): String { val z = s.ab ?: s.an ?: return ""; return listOfNotNull(z.uhr(), lage(z, echtzeit, s.ausfall).ifEmpty { null }, s.gleis?.let { gleis(it, m) }).joinToString("  ") }
    fun haltGesprochen(s: Station, m: Mittel, echtzeit: Boolean, erster: Boolean, letzter: Boolean): String {
        val z = s.ab ?: s.an
        return listOfNotNull(s.halt.name, if (erster) tr("Start") else if (letzter) tr("Endstation") else null, z?.let { if (letzter) tr("Ankunft {0}", it.uhr()) else it.uhr() }, s.gleis?.let { gleis(it, m) }, z?.let { lageLang(it, echtzeit, s.ausfall).ifEmpty { null } }).joinToString(", ")
    }
    fun entfernung(m: Int) = if (m < 1000) tr("{0} Meter", (m / 10.0).roundToInt() * 10) else tr("{0} Kilometer", "%.1f".format(Sprache.ort, m / 1000.0))
    fun mittel(h: Halt) = h.mittel.sorted().joinToString(", ") { it.text }
}

class Speicher(c: Context) {
    private val p = c.getSharedPreferences("einstellungen", Context.MODE_PRIVATE)
    /** "auto", "hell" oder "dunkel" */
    var ansicht: String
        get() = p.getString("ansicht", "auto")!!
        set(v) = p.edit().putString("ansicht", v).apply()
    /** Suchgebiet: "de", "nachbarn" oder "alle". */
    var gebiet: String
        get() = p.getString("gebiet", "nachbarn")!!
        set(v) = p.edit().putString("gebiet", v).apply()
    /** Womit die App startet: "haltestellen", "tafel" oder "favoriten". */
    var start: String
        get() = p.getString("start", "haltestellen")!!
        set(v) = p.edit().putString("start", v).apply()
    /** Reihenfolge der Favoriten: false ist die eigene, true stellt den zuletzt genutzten nach oben. Die eigene Reihenfolge bleibt dabei erhalten. */
    var zuletztOben: Boolean
        get() = p.getBoolean("zuletztOben", false)
        set(v) = p.edit().putBoolean("zuletztOben", v).apply()
    val laender: Set<String> get() = when (gebiet) { "de" -> setOf("DE"); "nachbarn" -> setOf("DE", "AT", "CH", "LI", "LU", "FR", "BE", "NL", "DK", "PL", "CZ"); else -> emptySet() }

    fun favoriten(): List<Halt> = JSONArray(p.getString("favoriten", "[]")).objekte().map(Halt::aus)
    /** Die Favoriten so, wie sie zu sehen sind. Noch nie genutzte folgen in der eigenen Reihenfolge. */
    fun favoritenGezeigt() = if (zuletztOben) favoriten().sortedByDescending { genutzt(it) } else favoriten()
    fun genutzt(h: Halt) = p.getLong("genutzt:${h.schluessel}", 0)
    fun genutzt(h: Halt, wann: Long) { if (istFavorit(h)) p.edit().putLong("genutzt:${h.schluessel}", wann).apply() }
    fun istFavorit(h: Halt) = favoriten().any { it.schluessel == h.schluessel }
    /** Liefert, ob der Halt danach Favorit ist. */
    fun favoritUmschalten(h: Halt): Boolean {
        val l = favoriten(); val drin = l.any { it.schluessel == h.schluessel }
        p.edit().putString("favoriten", JSONArray((if (drin) l.filter { it.schluessel != h.schluessel } else l + h).map { it.json() }).toString()).apply()
        if (drin) { Art.entries.forEach { filter(h, it, Filter.ALLES) }; p.edit().remove("genutzt:${h.schluessel}").apply() }
        return !drin
    }
    /** Schiebt einen Favoriten an den Platz [ziel], gezählt ab 0. Liefert den neuen Platz. */
    fun favoritSchieben(von: Int, ziel: Int): Int {
        val l = favoriten().toMutableList(); if (von !in l.indices) return von
        val z = ziel.coerceIn(l.indices); l.add(z, l.removeAt(von))
        p.edit().putString("favoriten", JSONArray(l.map { it.json() }).toString()).apply()
        return z
    }

    /** Gemerkter Filter eines Favoriten. */
    fun filter(h: Halt, a: Art) = Filter.aus(p.getString("filter:$a:${h.schluessel}", null))
    fun filter(h: Halt, a: Art, f: Filter) = p.edit().apply { val k = "filter:$a:${h.schluessel}"; if (f.aktiv) putString(k, f.text()) else remove(k) }.apply()

    /** Abgewählte Verkehrsmittel. Mit [halt] die Auswahl für diesen Halt, sonst oder solange dort nichts gewählt ist, die allgemeine. */
    fun aus(halt: Halt? = null): Set<Mittel> = (halt?.let { p.getStringSet("aus:${it.schluessel}", null) } ?: p.getStringSet("aus", null)).orEmpty().mapNotNull { n -> Mittel.entries.firstOrNull { it.name == n } }.toSet()
    fun aus(halt: Halt?, v: Set<Mittel>) = p.edit().putStringSet(if (halt == null) "aus" else "aus:${halt.schluessel}", v.map { it.name }.toSet()).apply()
    /** Zahl der Haltestellen mit eigener Auswahl. */
    val eigeneAuswahlen get() = p.all.keys.count { it.startsWith("aus:") }
    /** Löscht nur die Auswahl einzelner Haltestellen. Die globale Auswahl und die Favoriten bleiben. */
    fun auswahlZuruecksetzen() = p.edit().apply { p.all.keys.filter { it.startsWith("aus:") }.forEach { remove(it) } }.apply()
}
