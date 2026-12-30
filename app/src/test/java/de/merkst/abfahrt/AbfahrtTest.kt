package de.merkst.abfahrt

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File
import java.net.ServerSocket
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "de-w411dp-h891dp-xhdpi")
class AbfahrtTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private fun datei(n: String) = javaClass.classLoader!!.getResource(n)!!.readText()
    private lateinit var server: ServerSocket
    private val anfragen = Collections.synchronizedList(ArrayList<String>())
    private var code = "200 OK"
    /** Verlegt den ersten Tag der Testdaten so, dass die erste Fahrt in [vorlauf] Minuten kommt. */
    private var vorlauf: Long? = null
    private fun jetztig(t: String): String { val v = vorlauf ?: return t; val z = Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ"); val erste = Instant.parse(z.find(t.substringAfter("scheduled"))!!.value); val d = java.time.Duration.between(erste, Instant.now().plusSeconds(v * 60)); return z.replace(t) { Instant.parse(it.value).plus(d).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString() } }
    private val marburg get() = Quelle.treffer(JSONArray(datei("suche.json")))[0]

    @Before fun an() {
        server = ServerSocket(0)
        Thread {
            try { while (true) server.accept().use { s ->
                val r = s.getInputStream().bufferedReader(); val pfad = URLDecoder.decode(r.readLine().orEmpty().split(" ").getOrElse(1) { "" }, "UTF-8"); var z = r.readLine()
                while (!z.isNullOrEmpty()) { if (z.startsWith("User-Agent")) anfragen += "$pfad | $z"; z = r.readLine() }
                val alt = "alteKennung" in pfad
                val b = datei(when { "map/stops" in pfad -> { val h = pfad.substringAfter("max=").substringBefore(",").toDouble() - 50.706; if (h < .01) "stops0.8.json" else if (h < .03) "stops2.5.json" else "stops7.json" }
                    "geocode" in pfad -> "suche.json"; "trip" in pfad -> "fahrt.json"; else -> "tafel.json" }).let { if ("arriveBy" in pfad) it.replace("\"departure\"", "\"arrival\"").replace("\"scheduledDeparture\"", "\"scheduledArrival\"") else it }.let { jetztig(it) }.toByteArray()
                s.getOutputStream().apply { write("HTTP/1.1 ${if (alt) "404 Weg" else code}\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(b); flush() }
            } } catch (e: java.io.IOException) { }
        }.start()
        Quelle.basis = "http://127.0.0.1:${server.localPort}"
    }
    @After fun aus() { server.close() }

    // Daten
    @Test fun umgebungWaechstAufDemLand() = runBlocking {
        val l = Quelle.umgebung(50.70612, 8.69812)
        assertEquals(10, l.size); assertEquals("Fronhausen Bahnhof Westseite", l[0].first.name); assertEquals(l.sortedBy { it.second }, l); assertEquals(10, l.map { it.first.name }.toSet().size)
        assertEquals("Erst eng, dann weiter, und nicht mehr als nötig", 2, anfragen.size)
        assertTrue("Kennung mit Kontakt", anfragen.all { "Abfahrtstafel/" in it && "apps@merkst.de" in it }); assertFalse("Genauer Standort bleibt hier", anfragen.any { "50.70612" in it || "8.69812" in it })
        assertTrue(l.first { it.first.name == "Fronhausen Bahnhof" }.first.mittel.containsAll(setOf(Mittel.REGIO)))
    }
    @Test fun tafelLesen() {
        val t = Quelle.tafel(JSONObject(datei("tafel.json"))); assertEquals(30, t.abfahrten.size); assertNotNull(t.weiter)
        for (a in t.abfahrten) { assertTrue(a.linie.isNotBlank() && a.ziel.isNotBlank()); assertFalse("Zugnummer gekürzt: ${a.linie}", Regex("\\(\\d+\\)$").containsMatchIn(a.linie)); assertFalse(Regex("<|null").containsMatchIn(Worte.gesprochen(a) + Worte.zeile1(a) + Worte.zeile2(a))) }
        assertEquals(t.abfahrten.sortedBy { it.zeit.ist }.map { it.fahrt }.toSet(), t.abfahrten.map { it.fahrt }.toSet())
    }
    @Test fun fahrtLesen() {
        val f = Quelle.fahrt(JSONObject(datei("fahrt.json"))); assertTrue(f.stationen.size > 5); assertNull(f.stationen.first().an); assertNull(f.stationen.last().ab); assertEquals("RE30", f.linie)
        assertTrue(f.stationen.any { it.halt.name == "Marburg Hauptbahnhof" })
    }
    @Test fun verspaetungGesprochen() {
        val z = ZoneId.of("Europe/Berlin"); val p = Instant.parse("2026-12-23T09:35:00Z")
        fun a(min: Long, gleis: String? = "5", plan: String? = "4", weg: Boolean = false, m: Mittel = Mittel.REGIO) = Abfahrt("x", "RE30", "Frankfurt", m, Zeit(p, p.plusSeconds(min * 60), z), gleis, plan, true, weg, emptyList())
        val heute = LocalDate.of(2026, 12, 23)
        assertEquals("3 Minuten später, geplant 10:35", Worte.lageLang(a(3).zeit, true, false)); assertEquals("1 Minute später, geplant 10:35", Worte.lageLang(a(1).zeit, true, false)); assertEquals("fällt aus", Worte.lageLang(a(3).zeit, true, true)); assertEquals("pünktlich", Worte.lageLang(a(0).zeit, true, false)); assertEquals("", Worte.lageLang(a(0).zeit, false, false))
        assertTrue(Worte.zeile1(a(3)), Worte.zeile1(a(3)).endsWith("10:38  +3  Gleis 5 statt 4")); assertTrue("Steig B4" in Worte.zeile1(a(0, "B4", "B4", m = Mittel.BUS)))
        assertEquals("", Worte.tag(a(0).zeit, heute)); assertEquals("morgen", Worte.tag(a(0).zeit, heute.minusDays(1))); assertEquals("Mittwoch", Worte.tag(a(0).zeit, heute.minusDays(4)))
        assertEquals("80 Meter", Worte.entfernung(83)); assertEquals("1,4 Kilometer", Worte.entfernung(1420))
    }
    @Test fun auswahlJeHalt() = runBlocking {
        val s = c.app.speicher; val m = marburg; val steig = m.copy(id = m.id + ":3:5"); val anders = m.copy(id = "de-DELFI_de:06534:11084")
        s.aus(null, setOf(Mittel.FERNBUS)); s.aus(m, setOf(Mittel.BUS, Mittel.RUFBUS))
        assertEquals(setOf(Mittel.BUS, Mittel.RUFBUS), s.aus(steig)); assertEquals(setOf(Mittel.FERNBUS), s.aus(anders))
        Quelle.abfahrten(m, s.aus(m)); val q = anfragen.last().substringAfter("mode=").substringBefore(" "); assertTrue(q, "REGIONAL_RAIL" in q && "HIGHSPEED_RAIL" in q && "BUS" !in q.split(",") && "ODM" !in q)
        val global = s.aus(); s.auswahlZuruecksetzen(); assertEquals("Globale Auswahl bleibt", global, s.aus()); assertEquals("und gilt wieder am Halt", global, s.aus(m)); s.aus(null, emptySet()); Quelle.abfahrten(m, s.aus(m)); assertFalse("mode=" in anfragen.last())
        assertTrue(s.favoritUmschalten(m)); assertTrue(s.istFavorit(steig)); assertEquals(m.copy(land = ""), s.favoriten()[0]); assertFalse(s.favoritUmschalten(steig)); assertTrue(s.favoriten().isEmpty())
    }
    @Test fun gemerkterHaltMitAlterKennung() = runBlocking { assertEquals(30, Quelle.abfahrten(marburg.copy(id = "alteKennung"), emptySet()).abfahrten.size) }

    /** Nur von Hand, mit LIVE=1: einmal gegen den echten Dienst. */
    @Test fun echterDienst() = runBlocking {
        if (System.getenv("LIVE") == null) return@runBlocking
        Quelle.basis = "https://api.transitous.org"; val f = File("/tmp/live.txt"); f.writeText("")
        for ((la, lo) in listOf(50.7061 to 8.6981, 52.5251 to 13.3694, 54.18 to 7.89)) f.appendText(Quelle.umgebung(la, lo).joinToString("\n", postfix = "\n\n") { "${it.first.name}, ${Worte.entfernung(it.second)}, ${Worte.mittel(it.first)}" })
        for (n in listOf("Frankfurt Hauptbahnhof", "Hannover Kröpcke", "Jena Paradies", "Marburg Hauptbahnhof", "Berlin Hauptbahnhof")) {
            val h = Quelle.suchen(n, setOf("DE"), 50.7 to 8.7).first(); val t = Quelle.abfahrten(h, emptySet(), n = 8); val b = Quelle.abfahrten(h, emptySet(), n = 120).abfahrten; f.appendText(h.name + "\n" + Art.entries.joinToString("\n", postfix = "\n") { x -> x.ordnen(b.flatMap { x.werte(it) }).joinToString(" | ") { x.text(it) } } + t.abfahrten.joinToString("\n", postfix = "\n") { Worte.gesprochen(it) })
            val x = Quelle.fahrt(t.abfahrten[0].fahrt); f.appendText("  ${x.linie}, ${x.betreiber}, ${x.stationen.size} Halte, " + Worte.haltGesprochen(x.stationen.last(), x.mittel, x.echtzeit, false, true) + "\n\n")
        }
    }

    // Oberfläche
    private fun warten(f: () -> Boolean) { val ende = System.currentTimeMillis() + 15000; while (!f() && System.currentTimeMillis() < ende) { Thread.sleep(20); shadowOf(Looper.getMainLooper()).idle() }; assertTrue("Zeit abgelaufen", f()); shadowOf(Looper.getMainLooper()).idle() }
    private fun alle(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { alle(v.getChildAt(it)) } else emptyList()
    private fun sichtbar(a: android.app.Activity) = alle(a.window.decorView).filter { it.isShown }
    private fun knopf(a: android.app.Activity, t: String) = sichtbar(a).first { it.isClickable && it !is android.widget.RadioButton && ((it as? TextView)?.text?.toString() == t || it.contentDescription?.toString() == t) }
    private fun karten(a: android.app.Activity) = sichtbar(a).filterIsInstance<RecyclerView>().flatMap { r -> (0 until r.childCount).map { r.getChildAt(it) } }
    private fun legen(a: android.app.Activity) { val d = c.resources.displayMetrics; a.window.decorView.apply { measure(View.MeasureSpec.makeMeasureSpec(d.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(d.heightPixels, View.MeasureSpec.EXACTLY)); layout(0, 0, measuredWidth, measuredHeight) } }
    private fun bild(a: android.app.Activity, n: String) {
        legen(a); val v = a.window.decorView
        for (x in sichtbar(a)) if (x.isClickable) {
            assertTrue("Ziel zu klein: ${(x as? TextView)?.text ?: x.contentDescription} ${x.width}x${x.height}", x.height >= 96 && x.width >= 96)
            assertTrue("Ohne Namen: $x", !(x as? TextView)?.text.isNullOrEmpty() || !x.contentDescription.isNullOrEmpty() || (x as? EditText)?.hint != null)
        }
        for (x in sichtbar(a)) if (x is TextView && x !is EditText && x.layout != null) for (i in 0 until x.layout.lineCount) assertEquals("Abgeschnitten: ${x.text}", 0, x.layout.getEllipsisCount(i))
        System.getenv("BILDER")?.let { o -> File(o).mkdirs(); val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888); v.draw(Canvas(b)); File(o, "$n.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }
    private fun standort() {
        shadowOf(c as android.app.Application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        c.app.ort = Location("test").apply { latitude = 50.70612; longitude = 8.69812 }
        shadowOf(c.getSystemService(LocationManager::class.java)).apply { for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER)) setProviderEnabled(p, false) }
    }
    private fun hauptseite(n: String) {
        standort(); c.app.speicher.favoritUmschalten(marburg)
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); warten { legen(a); karten(a).size >= 5 }
        assertTrue(karten(a)[0].contentDescription.toString(), karten(a)[0].contentDescription.startsWith("Fronhausen Bahnhof Westseite. ")); bild(a, "umgebung$n")
        knopf(a, "Kopieren").performClick(); val t = c.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString(); assertTrue(t, t.startsWith("Haltestellen in der Nähe\n\nFronhausen Bahnhof Westseite\n")); assertEquals("Alle zehn, nicht nur die sichtbaren", 11, t.split("\n\n").size)
        karten(a)[0].performClick(); assertEquals(TafelActivity::class.java.name, shadowOf(a).nextStartedActivity.component!!.className)
        knopf(a, "Favoriten").performClick(); shadowOf(Looper.getMainLooper()).idle(); legen(a); assertEquals(1, karten(a).size); bild(a, "favoriten$n")
        // Umsortieren über Halten und über die Aktionen von TalkBack
        val b1 = marburg.copy(id = "de:06534:1", name = "Bei Stein"); val b2 = marburg.copy(id = "de:06534:2", name = "Chausseehaus"); c.app.speicher.favoritUmschalten(b1); c.app.speicher.favoritUmschalten(b2)
        knopf(a, "Umgebung").performClick(); knopf(a, "Favoriten").performClick(); shadowOf(Looper.getMainLooper()).idle(); legen(a);
        val namen = { c.app.speicher.favoriten().map { it.name.substringBefore(" ") } }
        assertEquals(listOf("Marburg", "Bei", "Chausseehaus"), namen())
        fun aktion(k: View, t: String) { val i = k.createAccessibilityNodeInfo(); k.performAccessibilityAction(i.actionList.first { it.label == t }.id, null); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400)); legen(a) }
        aktion(karten(a).first { it.contentDescription.startsWith("Chausseehaus") }, "An die erste Stelle"); assertEquals(listOf("Chausseehaus", "Marburg", "Bei"), namen())
        aktion(karten(a).first { it.contentDescription.startsWith("Bei") }, "Nach oben"); assertEquals(listOf("Chausseehaus", "Bei", "Marburg"), namen())
        aktion(karten(a).first { it.contentDescription.startsWith("Chausseehaus") }, "Nach oben"); assertEquals("Oben ist Schluss", listOf("Chausseehaus", "Bei", "Marburg"), namen())
        karten(a).first { it.contentDescription.startsWith("Chausseehaus") }.performLongClick(); val d = ShadowAlertDialog.getLatestAlertDialog(); shadowOf(d).clickOnItem(3); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400)); legen(a); assertEquals(listOf("Bei", "Marburg", "Chausseehaus"), namen())
        warten { legen(a); karten(a).sortedBy { it.top }.map { it.contentDescription.toString().substringBefore(" ").substringBefore(".").substringBefore(",") } == namen() }
        assertEquals("Anzeige folgt", listOf("Bei", "Marburg", "Chausseehaus"), karten(a).sortedBy { it.top }.map { it.contentDescription.toString().substringBefore(" ").substringBefore(".").substringBefore(",") })
        // Halten und ziehen mit dem Finger: der oberste Eintrag wandert nach unten
        val roller = sichtbar(a).filterIsInstance<RecyclerView>().single(); val erste = karten(a).minBy { it.top }; val hoehe = erste.height.toFloat(); val t0 = android.os.SystemClock.uptimeMillis()
        fun finger(art: Int, y: Float) { val e = android.view.MotionEvent.obtain(t0, android.os.SystemClock.uptimeMillis(), art, 200f, y, 0); roller.dispatchTouchEvent(e); e.recycle(); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(60)); Thread.sleep(30); shadowOf(Looper.getMainLooper()).idle(); legen(a) }
        val dialoge = ShadowAlertDialog.getShownDialogs().size
        finger(android.view.MotionEvent.ACTION_DOWN, erste.top + 20f); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700))
        for (n in 1..12) finger(android.view.MotionEvent.ACTION_MOVE, erste.top + 20f + n * hoehe / 8); finger(android.view.MotionEvent.ACTION_UP, erste.top + 20f + 1.5f * hoehe); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
        assertNotEquals("Ziehen sortiert um", "Bei", namen().first()); assertEquals("Ziehen öffnet kein Menü", dialoge, ShadowAlertDialog.getShownDialogs().size)
        c.app.speicher.favoritUmschalten(b1); c.app.speicher.favoritUmschalten(b2)
        knopf(a, "Einstellungen").performClick(); bild(a, "einstellungen$n")
        knopf(a, "Für alle Haltestellen wählen").performClick(); bild(a, "auswahl$n"); schalter(a).first { it.text == "Fernbus" }.performClick(); knopf(a, "Fertig").performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Global gilt überall ohne eigene Auswahl", setOf(Mittel.FERNBUS), c.app.speicher.aus(marburg)); knopf(a, "Verkehrsmittel für alle Haltestellen, 9 von 10 an")
        fun frage() = shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString()
        knopf(a, "Zurücksetzen").performClick(); assertTrue(frage(), frage().startsWith("Es gibt keine individuellen"))
        c.app.speicher.aus(marburg, setOf(Mittel.BUS)); knopf(a, "Zurücksetzen").performClick(); assertTrue(frage(), frage().startsWith("Für eine Haltestelle wurden individuelle")); ShadowAlertDialog.getLatestAlertDialog().getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Halt folgt wieder der globalen Auswahl", setOf(Mittel.FERNBUS), c.app.speicher.aus(marburg)); assertTrue("Favorit bleibt", c.app.speicher.istFavorit(marburg)); c.app.speicher.aus(null, emptySet())
        knopf(a, "Umgebung").performClick(); val f = sichtbar(a).filterIsInstance<EditText>().single(); f.setText("Marburg Haupt")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(700)); warten { legen(a); karten(a).firstOrNull()?.contentDescription?.startsWith("Marburg Hauptbahnhof") == true }; bild(a, "suche$n")
        a.onBackPressedDispatcher.onBackPressed(); shadowOf(Looper.getMainLooper()).idle(); assertEquals("", f.text.toString()); assertFalse(a.isFinishing); legen(a); assertTrue(karten(a)[0].contentDescription.startsWith("Fronhausen"))
        a.finish()
    }
    private fun unterseiten(n: String) {
        val a = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(a); karten(a).size >= 4 }; bild(a, "tafel$n")
        knopf(a, "Ankunft").performClick(); warten { legen(a); karten(a).any { " aus " in it.contentDescription } }; bild(a, "ankunft$n")
        knopf(a, "Abfahrt").performClick(); warten { legen(a); karten(a).any { " nach " in it.contentDescription } }
        knopf(a, "Als Favorit merken").performClick(); assertTrue(c.app.speicher.istFavorit(marburg)); knopf(a, "Favorit entfernen").performClick(); assertFalse(c.app.speicher.istFavorit(marburg))
        knopf(a, "Kopieren").performClick(); val t = c.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString(); assertTrue(t, t.startsWith("Abfahrten Marburg Hauptbahnhof, ")); assertTrue(t.split("\n\n").size >= 31)
        knopf(a, "Verkehrsmittel für diese Haltestelle, alle an").performClick(); val s = schalter(a); assertEquals(listOf("Fernzüge", "Regionalzüge", "Bus", "Rufbus und Anruftaxi"), s.map { it.text.toString() }); assertTrue(s.all { it.isChecked })
        s.forEach { it.performClick() }; assertEquals("Eins bleibt an", 1, s.count { it.isChecked }); s[1].performLongClick(); assertEquals(listOf("Regionalzüge"), s.filter { it.isChecked }.map { it.text.toString() }); s.forEach { if (!it.isChecked) it.performClick() }
        s[2].performClick(); knopf(a, "Fertig").performClick(); shadowOf(Looper.getMainLooper()).idle(); assertEquals(setOf(Mittel.BUS), c.app.speicher.aus(marburg)); assertEquals("Gilt nur hier", emptySet<Mittel>(), c.app.speicher.aus()); knopf(a, "Verkehrsmittel für diese Haltestelle, 3 von 4 an"); warten { anfragen.last().let { "stoptimes" in it && "mode=" in it } }
        c.app.speicher.auswahlZuruecksetzen(); karten(a)[0].performClick(); val i = shadowOf(a).nextStartedActivity; assertEquals(FahrtActivity::class.java.name, i.component!!.className); a.finish()
        val f = Robolectric.buildActivity(FahrtActivity::class.java, i).setup().get(); warten { legen(f); karten(f).size >= 4 }; legen(f); assertTrue("Springt zum eigenen Halt", karten(f).any { "Gewählter Halt" in it.contentDescription }); bild(f, "fahrt$n")
        karten(f)[0].performClick(); assertEquals(TafelActivity::class.java.name, shadowOf(f).nextStartedActivity.component!!.className); f.finish()
    }
    @Test fun minutenUndHerkunft() {
        val z = ZoneId.of("Europe/Berlin"); val jetzt = Instant.parse("2026-12-23T09:00:50Z")
        fun a(min: Long) = Abfahrt("x", "RE30", "Frankfurt", Mittel.REGIO, Zeit(Instant.parse("2026-12-23T09:00:00Z").plusSeconds(min * 60), Instant.parse("2026-12-23T09:00:00Z").plusSeconds(min * 60), z), null, null, true, false, emptyList(), "Kassel")
        fun w(min: Long, kurz: Boolean = false) = Worte.wann(a(min).zeit, kurz, jetzt)
        assertEquals("10:25, in 25 Minuten", w(25)); assertEquals("10:25  in 25 Min.", w(25, true)); assertEquals("10:01, in 1 Minute", w(1)); assertEquals("10:00, jetzt", w(0)); assertEquals("11:00, in 60 Minuten", w(60))
        assertEquals("11:25  in 85 Min.", w(85, true)); assertEquals("11:30, in 90 Minuten", w(90)); assertEquals("11:31", w(91)); assertEquals("09:59", w(-1))
        assertEquals("morgen, 10:00", w(1440)); assertEquals("übermorgen  10:00", w(2880, true)); assertEquals("gestern, 10:00", w(-1440)); assertEquals("Samstag, 10:00", w(4320)); assertEquals("Dienstag, 10:00", w(6 * 1440)); assertEquals("Mittwoch, 30.12., 10:00", w(7 * 1440))
        val spaet = Zeit(Instant.parse("2026-12-23T23:05:00Z"), Instant.parse("2026-12-23T23:05:00Z"), z); assertEquals("Über Mitternacht ohne Tag", "00:05, in 10 Minuten", Worte.wann(spaet, false, Instant.parse("2026-12-23T22:55:00Z")))
        assertEquals("RE30  aus Kassel", Worte.zeile2(a(5), true)); assertTrue("RE30 aus Kassel" in Worte.gesprochen(a(5), true)); assertTrue("RE30 nach Frankfurt" in Worte.gesprochen(a(5)))
    }
    @Test fun ankunftGiltNurKurz() {
        val a = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup(); val s = a.get(); warten { legen(s); karten(s).size >= 4 }
        assertFalse("arriveBy" in anfragen.last())
        knopf(s, "Ankunft").performClick(); warten { anfragen.last().let { "arriveBy=true" in it && "direction=LATER" in it } }
        warten { legen(s); karten(s).any { " aus " in it.contentDescription } }; assertTrue(knopf(s, "Ankunft").isSelected)
        knopf(s, "Kopieren").performClick(); val t = c.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString(); assertTrue(t, t.startsWith("Ankünfte "))
        a.pause().stop().restart().start().resume(); assertFalse(knopf(s, "Ankunft").isSelected); assertTrue(knopf(s, "Abfahrt").isSelected)
        warten { "arriveBy" !in anfragen.last() }; s.finish()
    }
    @Test fun zurueckKurzUndLang() {
        val s = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); legen(s)
        fun zur() = sichtbar(s).first { it.contentDescription == "Zurück, halten für Startseite" }
        zur().performLongClick(); val i = shadowOf(s).nextStartedActivity; assertEquals(MainActivity::class.java.name, i.component!!.className); assertTrue(i.flags and android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertEquals("zur Haltestellenauswahl", zur().createAccessibilityNodeInfo().actionList.first { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK }.label)
        assertFalse(s.isFinishing); zur().performClick(); assertTrue(s.isFinishing)
    }
    @Test fun ringFuelltSichBeimHalten() {
        val s = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(s); karten(s).size >= 4 }
        val z = sichtbar(s).first { it is Zurueckknopf }; val t0 = android.os.SystemClock.uptimeMillis()
        fun finger(art: Int) { val e = android.view.MotionEvent.obtain(t0, android.os.SystemClock.uptimeMillis(), art, z.width / 2f, 40f, 0); z.dispatchTouchEvent(e); e.recycle() }
        // Bildtakt anhalten, sonst dreht der Test die Uhr bis zum Ende der Animation weiter
        org.robolectric.shadows.ShadowChoreographer.setPaused(true); org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(15))
        finger(android.view.MotionEvent.ACTION_DOWN); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(330))
        assertNull("Zu früh", shadowOf(s).nextStartedActivity); (z as Zurueckknopf).ring(.6f); bild(s, "ring_halb")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400)); assertEquals(MainActivity::class.java.name, shadowOf(s).nextStartedActivity.component!!.className)
        finger(android.view.MotionEvent.ACTION_UP); shadowOf(Looper.getMainLooper()).idle(); assertFalse("Halten geht nicht zusätzlich zurück", s.isFinishing); org.robolectric.shadows.ShadowChoreographer.setPaused(false); s.finish()
    }
    @Test fun englischVollstaendig() {
        val text = Regex("\\btr\\((\"(?:[^\"\\\\]|\\\\.)*\")"); val quellen = listOf("Daten.kt", "Oberflaeche.kt").map { File("src/main/java/de/merkst/abfahrt/$it").readText() }
        val alle = quellen.flatMap { q -> text.findAll(q).map { JSONArray("[" + it.groupValues[1] + "]").getString(0) } } + Mittel.entries.map { it.deutsch } + Schub.entries.map { it.deutsch }
        assertTrue(alle.size > 100); assertEquals("Ohne Übersetzung", emptyList<String>(), alle.filter { it !in ENGLISCH }); assertEquals("Überflüssig", emptySet<String>(), ENGLISCH.keys - alle.toSet())
        val luecke = Regex("\\{\\d\\}"); for ((a, b) in ENGLISCH) assertEquals(a, luecke.findAll(a).map { it.value }.toSet(), luecke.findAll(b).map { it.value }.toSet())
    }
    @Test fun aufEnglisch() {
        RuntimeEnvironment.setQualifiers("en-rGB-w360dp-h740dp-xhdpi"); standort(); c.app.onConfigurationChanged(c.resources.configuration); assertTrue(Sprache.englisch)
        try {
            val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); warten { legen(a); karten(a).isNotEmpty() }; bild(a, "en_umgebung"); val gesehen = ArrayList<String>()
            fun merken(x: android.app.Activity) { gesehen += sichtbar(x).flatMap { listOfNotNull((it as? TextView)?.text?.toString(), it.contentDescription?.toString()) } }
            merken(a); knopf(a, "Settings").performClick(); bild(a, "en_einstellungen"); merken(a)
            knopf(a, "Instructions").performClick(); val anl = shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString(); assertTrue(anl, "Hold it to go straight to the stop selection" in anl && "Arrivals" in anl); a.finish()
            val s = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(s); karten(s).size >= 2 }; assertTrue("language=en" in anfragen.last()); bild(s, "en_tafel"); knopf(s, "Filter: All platforms").performClick(); warten { schalter(s).isNotEmpty() }; bild(s, "en_auswahl"); merken(s); schalter(s).let { l -> l[0].performClick(); l[2].performClick() }; knopf(s, "Done").performClick(); warten { legen(s); karten(s).isNotEmpty() }
            knopf(s, "Filter: All lines").performClick(); shadowOf(Looper.getMainLooper()).idle(); merken(s); schalter(s)[1].performClick(); knopf(s, "Done").performClick(); warten { legen(s); karten(s).isNotEmpty() }; bild(s, "en_filter"); merken(s)
            knopf(s, "Turn line filter off").performClick(); knopf(s, "Turn platform filter off").performClick(); warten { legen(s); karten(s).size >= 2 }; merken(s); assertTrue(karten(s).any { " to " in it.contentDescription })
            knopf(s, "Arrivals").performClick(); warten { legen(s); karten(s).any { " from " in it.contentDescription } }; bild(s, "en_ankunft"); merken(s)
            karten(s)[0].performClick(); val f = Robolectric.buildActivity(FahrtActivity::class.java, shadowOf(s).nextStartedActivity).setup().get(); warten { legen(f); karten(f).size >= 2 }; bild(f, "en_fahrt"); merken(f); s.finish(); f.finish()
            assertEquals(emptyList<String>(), gesehen.filter { Regex("\\b(Gleis|Gleise|Linie|Linien|Ohne|Steig|nach|aus|Uhr|Stand|Abfahrten|Ankunft|Zurück|später|pünktlich|Meter|Bus und|Haltestelle|Minuten|für|und)\\b").containsMatchIn(it) })
        } finally { RuntimeEnvironment.setQualifiers("de-rDE"); c.app.onConfigurationChanged(c.resources.configuration) }
    }
    @Test fun minutenInBeidenAnsichten() {
        vorlauf = 57; 
        val s = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(s); karten(s).size >= 3 }
        fun zeigt() = karten(s).map { it.contentDescription.toString() }.also { println(it.take(3)) }
        assertTrue("Abfahrt", zeigt().all { " Minute" in it || " Stunde" in it }); knopf(s, "Ankunft").performClick(); warten { legen(s); karten(s).any { " aus " in it.contentDescription } }
        assertTrue("Ankunft", zeigt().all { " Minute" in it || " Stunde" in it }); s.finish()
    }
    @Test fun filterLogik() {
        fun a(linie: String, m: Mittel, gleis: String?, plan: String? = null) = Abfahrt("x", linie, "Z", m, Zeit(Instant.EPOCH, Instant.EPOCH, ZoneId.of("UTC")), gleis, plan, false, false, emptyList())
        val g = Art.GLEIS; val l = Art.LINIE
        assertEquals(setOf("g4"), g.werte(a("RE", Mittel.REGIO, "4 A-C"))); assertEquals(setOf("g4"), g.werte(a("RE", Mittel.REGIO, "4 D"))); assertEquals(setOf("g5", "g4"), g.werte(a("RE", Mittel.REGIO, "5", "4"))); assertEquals(setOf("s4"), g.werte(a("7", Mittel.BUS, "4"))); assertEquals(setOf("sPos. 5"), g.werte(a("7", Mittel.TRAM, "Pos. 5"))); assertEquals(setOf(Art.OHNE), g.werte(a("RE", Mittel.REGIO, null)))
        assertEquals(setOf("ICE"), l.werte(a("ICE 1577", Mittel.FERN, null))); assertEquals(setOf("RE30"), l.werte(a("RE30", Mittel.REGIO, null)))
        assertEquals(listOf("g1", "g4", "g12", "sA1", "sB2", "-"), g.ordnen(listOf("-", "sB2", "g12", "sA1", "g4", "g1"))); assertEquals(listOf("RB9", "RE30", "2", "10"), l.ordnen(listOf("10", "RE30", "2", "RB9")))
        val nur = Filter(true, setOf("g4")); assertTrue("Verlegter Zug bleibt sichtbar", nur.zeigt(setOf("g5", "g4"))); assertFalse(nur.zeigt(setOf("g5"))); assertFalse(nur.zeigt(setOf(Art.OHNE)))
        val ohne = Filter(false, setOf("g4")); assertFalse(ohne.zeigt(setOf("g4"))); assertTrue(ohne.zeigt(setOf("g5"))); assertTrue("Neue Gleise bleiben sichtbar", ohne.zeigt(setOf("g99"))); assertTrue(Filter.ALLES.zeigt(setOf("g4")))
        assertEquals(nur, Filter.aus(nur.text())); assertTrue(Mittel.BUS in nur.unnoetig() && Mittel.REGIO !in nur.unnoetig()); assertTrue(ohne.unnoetig().isEmpty()); assertTrue(Filter(true, setOf("g4", "s4")).unnoetig().isEmpty()); assertTrue(Filter(true, setOf(Art.OHNE)).unnoetig().isEmpty())
        assertEquals("Nur Gleis 4", Worte.filter(g, nur)); assertEquals("Ohne Gleis 4", Worte.filter(g, ohne)); assertEquals("Nur 3 Linien", Worte.filter(l, Filter(true, setOf("1", "2", "3")))); assertEquals("Nur Linie 7, Nur Gleis 4", Worte.filter(linkedMapOf(l to Filter(true, setOf("7")), g to nur)))
    }
    private fun schalter(a: android.app.Activity) = sichtbar(a).filterIsInstance<androidx.appcompat.widget.SwitchCompat>()
    @Test fun filterInDerTafel() {
        val sp = c.app.speicher; if (!sp.istFavorit(marburg)) sp.favoritUmschalten(marburg)
        val a = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(a); karten(a).size >= 4 }
        val alle0 = Quelle.tafel(JSONObject(datei("tafel.json"))).abfahrten
        fun oeffnen(t: String) { knopf(a, t).performClick(); warten { schalter(a).isNotEmpty() } }
        fun fertig(k: String = "Fertig") { knopf(a, k).performClick(); shadowOf(Looper.getMainLooper()).idle(); assertTrue(schalter(a).isEmpty()) }
        // Alle aus, dann nur einen Steig ein
        oeffnen("Filter: Alle Gleise"); schalter(a).let { s ->
            assertEquals("Alle Gleise", s[0].text.toString()); assertEquals(listOf("Gleis 5", "Steig A1"), s.drop(1).take(2).map { it.text.toString() }); assertEquals("Gleis unbekannt", s.last().text.toString()); assertTrue(s.all { it.isChecked })
            s[0].performClick(); assertTrue(s.none { it.isChecked }); s.first { it.text == "Steig B4" }.performClick(); assertFalse(s[0].isChecked); fertig() }
        warten { legen(a); karten(a).isNotEmpty() }; assertTrue(karten(a).all { "Steig B4" in it.contentDescription }); assertTrue("Bahn wird nicht abgefragt", anfragen.last().let { "mode=" in it && "REGIONAL_RAIL" !in it && "BUS" in it })
        knopf(a, "Filter: Nur Steig B4"); assertEquals(Filter(true, setOf("sB4")), sp.filter(marburg, Art.GLEIS)); assertTrue(sichtbar(a).any { "unbekanntem Gleis" in ((it as? TextView)?.text ?: "") }); bild(a, "filter_gleis")
        knopf(a, "Kopieren").performClick(); assertTrue(", Nur Steig B4, " in c.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text)
        // Der Favorit merkt sich den Filter
        val b = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(b); karten(b).isNotEmpty() }; assertTrue(karten(b).all { "Steig B4" in it.contentDescription }); b.finish()
        // Ausschalter neben dem Filter
        knopf(a, "Gleisfilter ausschalten").performClick(); warten { legen(a); karten(a).any { "Steig B4" !in it.contentDescription } }; assertEquals(Filter.ALLES, sp.filter(marburg, Art.GLEIS)); assertTrue(sichtbar(a).none { it.contentDescription == "Gleisfilter ausschalten" })
        // Einzelne Linie aussortieren
        val weg = alle0[0].linie; val name = Art.LINIE.text(weg)
        oeffnen("Filter: Alle Linien"); schalter(a).let { s -> s.first { it.text == name }.performClick(); assertFalse(s[0].isChecked); assertEquals(s.size - 2, s.count { it.isChecked }); bild(a, "filter_linien"); fertig() }
        warten { legen(a); karten(a).isNotEmpty() }; knopf(a, "Filter: Ohne $name"); assertEquals(Filter(false, setOf(weg)), sp.filter(marburg, Art.LINIE)); assertTrue(karten(a).none { ", $weg nach " in it.contentDescription })
        // Halten wählt nur einen Eintrag, Zurücksetzen alle
        oeffnen("Filter: Ohne $name"); schalter(a).let { s -> assertFalse(s.first { it.text == name }.isChecked); s[2].performLongClick(); assertEquals(1, s.count { it.isChecked }); fertig() }; assertTrue(sp.filter(marburg, Art.LINIE).let { it.nur && it.werte.size == 1 })
        warten { legen(a); karten(a).isNotEmpty() }; oeffnen("Filter: " + Worte.filter(Art.LINIE, sp.filter(marburg, Art.LINIE))); fertig("Zurücksetzen"); assertEquals(Filter.ALLES, sp.filter(marburg, Art.LINIE))
        // Alles aus ist kein Filter
        warten { legen(a); karten(a).isNotEmpty() }; oeffnen("Filter: Alle Gleise"); schalter(a).let { s -> s[0].performClick(); fertig() }; assertEquals(Filter.ALLES, sp.filter(marburg, Art.GLEIS))
        // Mit dem Favoriten geht auch sein Filter
        sp.filter(marburg, Art.GLEIS, Filter(true, setOf("g4"))); sp.favoritUmschalten(marburg); assertEquals(Filter.ALLES, sp.filter(marburg, Art.GLEIS)); a.finish()
    }
    @Test fun jederWegHinausUebernimmt() {
        val a = Robolectric.buildActivity(MainActivity::class.java).also { standort() }.setup().get(); val sp = c.app.speicher; warten { legen(a); karten(a).size >= 5 }
        fun titel() = sichtbar(a).filterIsInstance<TextView>().first { ViewCompat.isAccessibilityHeading(it) }.text.toString()
        // Tipp auf einen Reiter schließt die Liste, übernimmt sie und wechselt
        val opt = { sichtbar(a).first { it.contentDescription?.startsWith("Verkehrsmittel für alle Haltestellen") == true } }
        opt().performClick(); legen(a); assertEquals("Verkehrsmittel für alle Haltestellen", titel()); assertTrue(karten(a).isEmpty()); schalter(a).first { it.text == "Bus" }.performClick()
        knopf(a, "Favoriten").performClick(); shadowOf(Looper.getMainLooper()).idle(); assertTrue(schalter(a).isEmpty()); assertEquals("Favoriten", titel()); assertEquals(setOf(Mittel.BUS), sp.aus())
        // Zurück schließt nur die Liste
        opt().performClick(); schalter(a).first { it.text == "Fähre" }.performClick(); a.onBackPressedDispatcher.onBackPressed(); assertFalse(a.isFinishing); assertTrue(schalter(a).isEmpty()); assertEquals("Favoriten", titel()); assertEquals(setOf(Mittel.BUS, Mittel.FAEHRE), sp.aus())
        // Dieselbe Schaltfläche noch einmal schließt, statt neu zu öffnen
        opt().performClick(); assertTrue(schalter(a).isNotEmpty()); opt().performClick(); assertTrue(schalter(a).isEmpty())
        // Tippen ins Suchfeld ebenso
        opt().performClick(); knopf(a, "Alle einschalten").performClick(); assertEquals(emptySet<Mittel>(), sp.aus()); opt().performClick(); sichtbar(a).filterIsInstance<EditText>().single().setText("Ma"); assertTrue(schalter(a).isEmpty()); a.finish()
        // Verlassen der App, danach steht die Tafel mit dem Filter da
        val b = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup(); val t = b.get(); warten { legen(t); karten(t).size >= 4 }
        knopf(t, "Filter: Alle Gleise").performClick(); warten { schalter(t).isNotEmpty() }; schalter(t)[0].performClick(); schalter(t).first { it.text == "Steig B4" }.performClick()
        b.pause().stop().restart().start().resume(); assertTrue(schalter(t).isEmpty()); knopf(t, "Filter: Nur Steig B4"); assertTrue(titel(t).startsWith("Marburg"))
        // Favorit in der Leiste unten: schließt, übernimmt und merkt
        warten { legen(t); karten(t).isNotEmpty() }; knopf(t, "Filter: Nur Steig B4").performClick(); warten { schalter(t).isNotEmpty() }; schalter(t).first { it.text == "Gleis 5" }.performClick(); knopf(t, "Als Favorit merken").performClick()
        assertTrue(schalter(t).isEmpty()); assertTrue(sp.istFavorit(marburg)); assertEquals(Filter(true, setOf("sB4", "g5")), sp.filter(marburg, Art.GLEIS)); sp.favoritUmschalten(marburg); t.finish()
    }
    private fun titel(a: android.app.Activity) = sichtbar(a).filterIsInstance<TextView>().first { ViewCompat.isAccessibilityHeading(it) }.text.toString()
    @Test fun favoritEntfernenUndZurueck() {
        standort(); val sp = c.app.speicher; sp.favoriten().forEach { sp.favoritUmschalten(it) }; val nur = Filter(true, setOf("g4"))
        val l = listOf("Eins", "Zwei", "Drei").mapIndexed { i, n -> marburg.copy(id = "de:06534:$i", name = n) }; l.forEach { sp.favoritUmschalten(it) }; sp.filter(l[1], Art.GLEIS, nur)
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); knopf(a, "Favoriten").performClick()
        fun ruhe() { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400)); legen(a) }; fun namen() = sp.favoriten().map { it.name }
        warten { legen(a); karten(a).size == 3 }; fun karte(n: String) = karten(a).first { it.contentDescription.startsWith(n) }
        val aktionen = karte("Zwei").createAccessibilityNodeInfo().actionList; karte("Zwei").performAccessibilityAction(aktionen.single { it.label == "Aus Favoriten entfernen" }.id, null); ruhe()
        assertEquals(listOf("Eins", "Drei"), namen()); assertEquals(Filter.ALLES, sp.filter(l[1], Art.GLEIS)); warten { legen(a); karten(a).size == 2 }; bild(a, "favorit_entfernt")
        knopf(a, "Rückgängig: Zwei").performClick(); ruhe(); assertEquals(listOf("Eins", "Zwei", "Drei"), namen()); assertEquals(nur, sp.filter(l[1], Art.GLEIS)); assertTrue(sichtbar(a).none { (it as? TextView)?.text?.startsWith("Rückgängig") == true })
        // Der Stern ist für den Finger da und kein eigenes Element für TalkBack
        warten { legen(a); karten(a).size == 3 }; val stern = alle(karte("Eins")).single { it is android.widget.ImageButton }; assertFalse(stern.isImportantForAccessibility); stern.performClick(); ruhe(); assertEquals(listOf("Zwei", "Drei"), namen())
        knopf(a, "Umgebung").performClick(); knopf(a, "Favoriten").performClick(); assertTrue("Nach dem Wechsel weg", sichtbar(a).none { (it as? TextView)?.text?.startsWith("Rückgängig") == true })
        // Auch im Menü beim Halten, bis zum letzten
        for (n in listOf("Zwei", "Drei")) { warten { legen(a); karten(a).any { it.contentDescription.startsWith(n) } }; karte(n).performLongClick(); shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(4); ruhe() }
        assertTrue(namen().isEmpty()); assertTrue(sichtbar(a).any { (it as? TextView)?.text?.startsWith("Noch keine Favoriten") == true }); a.finish()
    }
    /** Schrift muss auf jeder Karte und jedem Hintergrund gut lesbar sein, in beiden Ansichten. */
    @Test fun kontraste() {
        for (q in listOf("+notnight", "+night")) { RuntimeEnvironment.setQualifiers(q)
            fun k(a: Int, b: Int) = androidx.core.graphics.ColorUtils.calculateContrast(c.getColor(a), c.getColor(b))
            for (g in listOf(R.color.grund, R.color.flaeche, R.color.blau_grund, R.color.blau_flaeche)) { assertTrue("$q schrift", k(R.color.schrift, g) >= 7); assertTrue("$q leise ${k(R.color.schrift_leise, g)}", k(R.color.schrift_leise, g) >= 4.5); assertTrue("$q stern ${k(R.color.akzent, g)}", k(R.color.akzent, g) >= 3); println("$q $g schrift ${k(R.color.schrift, g)} leise ${k(R.color.schrift_leise, g)} akzent ${k(R.color.akzent, g)}") }
            for (g in listOf(R.color.gelb_grund, R.color.gelb_flaeche)) assertTrue(k(R.color.gelb_schrift, g) >= 7) }
        RuntimeEnvironment.setQualifiers("+notnight")
    }
    /** Der äußere Rahmen fängt nur den Tastaturfokus ab. Für TalkBack darf er nicht zählen, sonst steht die Überschrift zweimal in der Wischfolge. */
    @Test fun rahmenOhneTalkBack() {
        standort(); val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); warten { legen(a); karten(a).isNotEmpty() }
        assertTrue(sichtbar(a).filter { it is ViewGroup && it !is RecyclerView && it.isFocusable && it.isImportantForAccessibility && it.contentDescription == null }.toString(), sichtbar(a).none { it is ViewGroup && it !is RecyclerView && it !is android.widget.ScrollView && it.isFocusable && it.isImportantForAccessibility && it.contentDescription == null }); a.finish()
    }
    // Automatik
    private fun halt(n: String, lat: Double, lon: Double = 8.7) = Halt("de:06534:$n", n, lat, lon)
    private fun stelle(h: Halt) = Stelle(h, listOf(h.lat to h.lon))
    /** Ein Grad Breite sind rund 111 Kilometer, also [m] Meter nach Norden. */
    private fun nord(m: Int, genau: Float = 10f, tempo: Float? = 0f) = Ort(50.0 + m / 111_195.0, 8.7, genau, tempo)
    @Test fun wacheEntscheidet() {
        fun h(n: String, m: Int) = halt(n, 50.0 + m / 111_195.0)
        val a = h("100", 0); val b = h("200", 400); val nah = h("300", 30); var fav = emptyList<Halt>()
        fun wache(vararg l: Halt) = Wache { fav }.apply { merken(nord(0), l.map(::stelle)) }
        val w = wache(a, b); assertEquals(a, w.erste(nord(20))); assertFalse(w.unsicher)
        assertNull("Unterwegs, noch nicht erreicht", w.weiter(nord(230))); assertNull("Fährt durch", w.weiter(nord(400, tempo = 9f))); assertEquals(a, w.aktuell)
        assertNull("Zu ungenau", w.weiter(nord(400, genau = 300f))); assertEquals("Hält dort", b, w.weiter(nord(400, tempo = 0.4f))); assertNull("Nur einmal", w.weiter(nord(405)))
        assertNull("Zwischen beiden bleibt es dabei", w.weiter(nord(190)).let { if (it == a) null else it })
        // Ein springender Standort lässt nichts zappeln
        val z = wache(a, h("400", 60)); z.erste(nord(5)); for (m in listOf(30, 45, 20, 48, 10)) assertNull("bei $m", z.weiter(nord(m))); assertEquals("400", z.weiter(nord(60))!!.name); for (m in listOf(30, 15, 45)) assertNull("zurück bei $m", z.weiter(nord(m)))
        // Dicht beieinander: Hinweis, oder der Favorit, oder der weiter oben stehende
        val d = wache(a, nah, h("500", -35)); assertEquals(a, d.erste(nord(0))); assertTrue(d.unsicher); fav = listOf(nah.copy(id = nah.id + ":1:2")); assertEquals(nah, d.erste(nord(0))); assertFalse(d.unsicher)
        assertNull("Der Favorit bleibt", d.weiter(nord(-5))); fav = listOf(h("500", -35), nah); assertEquals("500", d.erste(nord(0))!!.name)
        fav = listOf(b); assertEquals("Ein ferner Favorit zählt nicht", a, w.erste(nord(0)))
        assertNull("Weit und breit nichts", wache(h("600", 1500)).erste(nord(0))); assertFalse(w.fragen(nord(390))); assertTrue(w.fragen(nord(430))); assertTrue(w.vorausfragen(nord(430, tempo = 12f))); assertFalse(w.vorausfragen(nord(430, tempo = 40f)))
    }
    /** Zu Fuß wechselt die Tafel erst beim Stehenbleiben direkt an der Haltestelle, im Bus beim Halten auch etwas davor. */
    @Test fun wacheZuFussUndImBus() {
        val a = halt("100", 50.0); val b = halt("200", 50.0 + 400 / 111_195.0); var zeit = 0L
        val w = Wache({ zeit }) { emptyList() }.apply { merken(nord(0), listOf(a, b).map(::stelle)); erste(nord(0)) }
        assertNull("Geht vorbei", w.weiter(nord(400, tempo = 1.4f))); assertNull("Steht zu weit weg", w.weiter(nord(355))); assertEquals("Bleibt stehen", b, w.weiter(nord(385)))
        w.erste(nord(0)); assertNull(w.weiter(nord(200, tempo = 11f))); zeit = 60_000; assertNull("Ampel weit davor", w.weiter(nord(300))); assertEquals("Bus hält", b, w.weiter(nord(355, tempo = 1f)))
        w.erste(nord(0)); zeit = 400_000; assertNull("Längst ausgestiegen", w.weiter(nord(355)))
    }
    @Test fun favoritenReihenfolge() {
        val s = c.app.speicher; s.favoriten().forEach { s.favoritUmschalten(it) }; val l = listOf("Eins", "Zwei", "Drei").mapIndexed { i, n -> marburg.copy(id = "de:06534:$i", name = n) }; l.forEach { s.favoritUmschalten(it) }
        fun namen() = s.favoritenGezeigt().map { it.name }
        standort(); val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        fun ruhe() { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400)); legen(a) }
        fun aktionen(n: String) = karten(a).first { it.contentDescription.startsWith(n) }.createAccessibilityNodeInfo().actionList.mapNotNull { it.label?.toString() }
        try {
            knopf(a, "Favoriten").performClick(); warten { legen(a); karten(a).size == 3 }; assertTrue("Nach oben" in aktionen("Zwei"))
            knopf(a, "Einstellungen").performClick(); radio(a, "Zuletzt genutzte oben").performClick(); assertEquals("Noch keiner genutzt", listOf("Eins", "Zwei", "Drei"), namen())
            // Eine selbst geöffnete Tafel zählt, eine der Automatik nicht
            Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, l[2])).setup().get().finish(); Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, l[1]).putExtra("automatik", true)).setup().get().finish(); assertEquals(listOf("Drei", "Eins", "Zwei"), namen())
            sichtbar(a).first { (it as? TextView)?.text == "Favoriten" && it !is android.widget.RadioButton && it.isClickable }.performClick(); ruhe(); warten { legen(a); karten(a).size == 3 }; assertTrue(karten(a).minBy { it.top }.contentDescription.startsWith("Drei"))
            assertEquals("Verschieben entfällt, Entfernen bleibt", listOf("Aus Favoriten entfernen"), aktionen("Eins").filter { it.startsWith("Nach") || it.startsWith("An die") || it.startsWith("Aus") || it.startsWith("Versch") })
            karten(a).minBy { it.top }.performClick(); assertTrue("Öffnet den gezeigten", "Drei" in shadowOf(a).nextStartedActivity.getStringExtra("halt")!!)
            karten(a).first { it.contentDescription.startsWith("Drei") }.let { k -> k.performAccessibilityAction(k.createAccessibilityNodeInfo().actionList.single { it.label == "Aus Favoriten entfernen" }.id, null) }; ruhe(); assertEquals(listOf("Eins", "Zwei"), namen())
            knopf(a, "Rückgängig: Drei").performClick(); ruhe(); assertEquals(listOf("Drei", "Eins", "Zwei"), namen())
            knopf(a, "Einstellungen").performClick(); radio(a, "Eigene Reihenfolge").performClick(); assertEquals("Vorige Reihenfolge", listOf("Eins", "Zwei", "Drei"), namen())
            sichtbar(a).first { (it as? TextView)?.text == "Favoriten" && it !is android.widget.RadioButton && it.isClickable }.performClick(); ruhe(); warten { legen(a); karten(a).size == 3 }; assertTrue("Nach oben" in aktionen("Zwei"))
        } finally { s.zuletztOben = false; l.forEach { if (s.istFavorit(it)) s.favoritUmschalten(it) }; a.finish() }
    }
    private fun radio(a: android.app.Activity, t: String) = alle(a.window.decorView).filterIsInstance<android.widget.RadioButton>().first { it.text == t }
    private fun melde(lat: Double, lon: Double, tempo: Float = 0f, genau: Float = 8f) {
        shadowOf(c.getSystemService(LocationManager::class.java)).simulateLocation(LocationManager.GPS_PROVIDER, Location(LocationManager.GPS_PROVIDER).apply { latitude = lat; longitude = lon; accuracy = genau; speed = tempo; time = System.currentTimeMillis(); elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2100))
    }
    private fun gps() { standort(); shadowOf(c.getSystemService(LocationManager::class.java)).setProviderEnabled(LocationManager.GPS_PROVIDER, true) }
    @Test fun startMitTafel() {
        gps(); val s = c.app.speicher; s.favoriten().forEach { s.favoritUmschalten(it) }; s.start = "tafel"
        try {
            val m = Robolectric.buildActivity(MainActivity::class.java).setup(); val a = m.get(); legen(a); assertTrue(sichtbar(a).any { (it as? TextView)?.text == "Standort wird ermittelt" }); assertTrue("Dahinter ist nichts zu lesen", sichtbar(a).none { it is EditText }); assertEquals("Abfahrtstafel", a.title); bild(a, "start_lok")
            melde(50.70612, 8.69812); warten { shadowOf(a).peekNextStartedActivity() != null }; val i = shadowOf(a).nextStartedActivity; assertEquals(TafelActivity::class.java.name, i.component!!.className); assertTrue("Fronhausen" in i.getStringExtra("halt")!!)
            val tc = Robolectric.buildActivity(TafelActivity::class.java, i).setup(); val t = tc.get(); m.pause().stop(); assertTrue(c.app.automatik); warten { legen(t); karten(t).size >= 3 }; bild(t, "tafel_automatik")
            val an = { t.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0 }; assertTrue("Bildschirm bleibt an", an()); val erster = titel(t); assertTrue(erster, erster.startsWith("Fronhausen"))
            // Eine andere Haltestelle aus den Daten: im Vorbeifahren still, beim Halten Wechsel
            val ziel = runBlocking { Quelle.stellen(50.70612, 8.69812) }.map { it to it.meter(Ort(50.70612, 8.69812, 0f)) }.filter { it.second in 250..1100 }.minBy { it.second }.first; val (la, lo) = ziel.punkte[0]
            melde(la, lo, tempo = 12f); assertEquals(erster, titel(t))
            // „Neu laden“ holt auch während der Fahrt den Standort und nennt die neue Haltestelle, zurück genauso
            val neuKnopf = { sichtbar(t).first { it.contentDescription == "Aktualisieren" }.performClick() }
            neuKnopf(); warten { titel(t) != erster }; println("Neu geladen: ${titel(t)}"); warten { legen(t); karten(t).size >= 3 }
            melde(50.70612, 8.69812, tempo = 12f); neuKnopf(); warten { titel(t) == erster }; melde(la, lo, tempo = 12f)
            // Während einer Auswahl bleibt alles stehen
            sichtbar(t).first { it.contentDescription?.startsWith("Verkehrsmittel für diese") == true }.performClick(); melde(la, lo); assertTrue(titel(t).startsWith("Verkehrsmittel")); knopf(t, "Fertig").performClick(); assertEquals(erster, titel(t))
            val wunsch = { melde(la, lo); titel(t) != erster }; warten(wunsch); val neu = titel(t); println("Wechsel $erster nach $neu"); warten { legen(t); karten(t).size >= 3 }; assertTrue(c.app.wache.aktuell!!.name == neu)
            // Drehen behält die Haltestelle und die Automatik
            val b = android.os.Bundle(); t.let { tc.saveInstanceState(b) }; assertEquals(neu, Halt.aus(JSONObject(b.getString("halt")!!)).name); assertTrue(b.getBoolean("automatik"))
            // Der Reiter Favoriten beendet die Automatik
            knopf(t, "Favoriten").performClick(); val f = shadowOf(t).nextStartedActivity; assertEquals(1, f.getIntExtra("reiter", 0)); assertFalse(c.app.automatik); assertFalse(an()); tc.pause().stop()
            m.newIntent(f).restart().start().resume(); assertEquals("Favoriten", titel(a)); assertTrue(sichtbar(a).none { (it as? TextView)?.text == "Standort wird ermittelt" }); t.finish(); a.finish()
        } finally { s.start = "haltestellen"; c.app.automatik = false }
    }
    @Test fun startOhneStandortNimmtDieListe() {
        gps(); c.app.speicher.start = "tafel"
        try {
            val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(11)); assertFalse(c.app.automatik); assertTrue(sichtbar(a).any { (it as? TextView)?.text == "Der genaue Standort ist noch nicht bekannt." }); assertEquals("Haltestellen in der Nähe", titel(a)); assertNull(shadowOf(a).nextStartedActivity); bild(a, "start_liste"); a.finish()
            val b = Robolectric.buildActivity(MainActivity::class.java).setup().get(); b.onBackPressedDispatcher.onBackPressed(); assertFalse("Zurück führt zur Liste", b.isFinishing); assertEquals("Haltestellen in der Nähe", titel(b)); b.finish()
            code = "500 Kaputt"; val n = Robolectric.buildActivity(MainActivity::class.java).setup().get(); melde(50.70612, 8.69812); warten { sichtbar(n).any { (it as? TextView)?.text == "Keine Verbindung zum Fahrplandienst." } }; n.finish()
        } finally { c.app.speicher.start = "haltestellen"; code = "200 OK" }
    }
    @Test fun startMitFavoritenUndErklaerung() {
        standort(); val s = c.app.speicher; s.start = "favoriten"
        try {
            val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); assertEquals("Favoriten", titel(a)); assertEquals("Favoriten", a.title.toString()); val vorher = ShadowAlertDialog.getShownDialogs().size
            radio(a, "Haltestellen in der Nähe").performClick(); assertEquals("Ohne Erklärung", vorher, ShadowAlertDialog.getShownDialogs().size)
            radio(a, "Nächste Abfahrtstafel, wechselt mit dem Standort").performClick(); val d = ShadowAlertDialog.getLatestAlertDialog(); assertTrue(shadowOf(d).message.startsWith("Die App startet künftig")); d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); assertEquals("tafel", s.start)
            radio(a, "Nächste Abfahrtstafel, wechselt mit dem Standort").performClick(); assertEquals("Nur beim Umstellen", vorher + 1, ShadowAlertDialog.getShownDialogs().size); a.finish()
        } finally { s.start = "haltestellen" }
    }
    /** Mit Automatik schließt sich die App beim Verlassen. Geht nur der Bildschirm aus, bleibt sie. */
    @Test fun verlassen() {
        gps(); val s = c.app.speicher; s.start = "tafel"; val strom = shadowOf(c.getSystemService(android.os.PowerManager::class.java))
        try {
            val t = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg).putExtra("automatik", true)).setup(); assertTrue(c.app.automatik)
            strom.turnScreenOn(false); t.pause().stop(); assertTrue("Bildschirm aus", c.app.automatik); strom.turnScreenOn(true); t.restart().start().resume(); assertTrue(c.app.automatik)
            t.pause().stop(); assertFalse("Verlassen", c.app.automatik); t.get().finish()
            // Auch mit abgeschalteter Automatik schließt sie sich, aber nicht beim Öffnen des Browsers und nicht mit anderer Einstellung
            fun geschlossen(vorher: () -> Unit = {}): Boolean { val o = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup(); assertFalse(c.app.automatik); vorher(); c.app.geschlossen = 0; o.pause().stop(); o.get().finish(); return c.app.geschlossen > 0 }
            assertTrue(geschlossen()); assertFalse(geschlossen { c.app.kurzWeg = true }); s.start = "favoriten"; assertFalse(geschlossen())
        } finally { s.start = "haltestellen"; c.app.automatik = false; strom.turnScreenOn(true) }
    }
    @Test fun hell() { hauptseite("_hell"); c.app.speicher.favoritUmschalten(marburg); unterseiten("_hell") }
    @Test fun dunkel() { RuntimeEnvironment.setQualifiers("+night"); c.app.speicher.ansicht = "dunkel"; c.app.ansichtAnwenden(); hauptseite("_dunkel"); c.app.speicher.favoritUmschalten(marburg); unterseiten("_dunkel") }
    @Test fun ohneStandort() { val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); assertNotNull(shadowOf(a).nextStartedActivity); a.finish(); val b = Robolectric.buildActivity(MainActivity::class.java).setup().get(); assertTrue(anfragen.isEmpty()); b.finish() }
    @Test fun ohneNetz() { code = "500 Kaputt"; val a = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { sichtbar(a).any { (it as? TextView)?.text == "Keine Verbindung zum Fahrplandienst." } }; a.finish() }
}
