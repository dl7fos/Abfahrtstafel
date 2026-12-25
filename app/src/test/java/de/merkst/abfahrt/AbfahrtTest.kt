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
        assertTrue("Kennung mit Kontakt", anfragen.all { "Abfahrtstafel/" in it && "merkst.de@gmail.com" in it }); assertFalse("Genauer Standort bleibt hier", anfragen.any { "50.70612" in it || "8.69812" in it })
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
        assertEquals("", Worte.tag(a(0).zeit, heute)); assertEquals("morgen", Worte.tag(a(0).zeit, heute.minusDays(1))); assertEquals("Mittwoch, 23. Dezember", Worte.tag(a(0).zeit, heute.minusDays(4)))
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
        for (n in listOf("Frankfurt Hauptbahnhof", "Hannover Kröpcke", "Jena Paradies")) {
            val h = Quelle.suchen(n, setOf("DE"), 50.7 to 8.7).first(); val t = Quelle.abfahrten(h, emptySet(), n = 8); f.appendText("${h.name}\n" + t.abfahrten.joinToString("\n", postfix = "\n") { Worte.gesprochen(it) })
            val x = Quelle.fahrt(t.abfahrten[0].fahrt); f.appendText("  ${x.linie}, ${x.betreiber}, ${x.stationen.size} Halte, " + Worte.haltGesprochen(x.stationen.last(), x.mittel, x.echtzeit, false, true) + "\n\n")
        }
    }

    // Oberfläche
    private fun warten(f: () -> Boolean) { val ende = System.currentTimeMillis() + 15000; while (!f() && System.currentTimeMillis() < ende) { Thread.sleep(20); shadowOf(Looper.getMainLooper()).idle() }; assertTrue("Zeit abgelaufen", f()); shadowOf(Looper.getMainLooper()).idle() }
    private fun alle(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { alle(v.getChildAt(it)) } else emptyList()
    private fun sichtbar(a: android.app.Activity) = alle(a.window.decorView).filter { it.isShown }
    private fun knopf(a: android.app.Activity, t: String) = sichtbar(a).first { it.isClickable && ((it as? TextView)?.text?.toString() == t || it.contentDescription?.toString() == t) }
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
        knopf(a, "Für alle Haltestellen wählen").performClick(); ShadowAlertDialog.getLatestAlertDialog().let { d -> alle(d.window!!.decorView).filterIsInstance<androidx.appcompat.widget.SwitchCompat>().first { it.text == "Fernbus" }.performClick(); d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick() }; shadowOf(Looper.getMainLooper()).idle()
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
        c.app.speicher.zeitanzeige = "beides"; knopf(a, "Ankunft").performClick(); warten { legen(a); karten(a).any { " aus " in it.contentDescription } }; bild(a, "ankunft$n")
        c.app.speicher.zeitanzeige = "uhr"; knopf(a, "Abfahrt").performClick(); warten { legen(a); karten(a).any { " nach " in it.contentDescription } }
        knopf(a, "Als Favorit merken").performClick(); assertTrue(c.app.speicher.istFavorit(marburg)); knopf(a, "Favorit entfernen").performClick(); assertFalse(c.app.speicher.istFavorit(marburg))
        knopf(a, "Kopieren").performClick(); val t = c.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString(); assertTrue(t, t.startsWith("Abfahrten Marburg Hauptbahnhof, ")); assertTrue(t.split("\n\n").size >= 31)
        knopf(a, "Verkehrsmittel für diese Haltestelle, alle an").performClick(); val d = ShadowAlertDialog.getLatestAlertDialog(); val s = alle(d.window!!.decorView).filterIsInstance<androidx.appcompat.widget.SwitchCompat>(); assertEquals(listOf("Fernzüge", "Regionalzüge", "Bus", "Rufbus und Anruftaxi"), s.map { it.text.toString() }); assertTrue(s.all { it.isChecked })
        s.forEach { it.performClick() }; assertEquals("Eins bleibt an", 1, s.count { it.isChecked }); s[1].performLongClick(); assertEquals(listOf("Regionalzüge"), s.filter { it.isChecked }.map { it.text.toString() }); s.forEach { if (!it.isChecked) it.performClick() }
        s[2].performClick(); d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick(); shadowOf(Looper.getMainLooper()).idle(); assertEquals(setOf(Mittel.BUS), c.app.speicher.aus(marburg)); assertEquals("Gilt nur hier", emptySet<Mittel>(), c.app.speicher.aus()); knopf(a, "Verkehrsmittel für diese Haltestelle, 3 von 4 an"); warten { anfragen.last().let { "stoptimes" in it && "mode=" in it } }
        c.app.speicher.auswahlZuruecksetzen(); karten(a)[0].performClick(); val i = shadowOf(a).nextStartedActivity; assertEquals(FahrtActivity::class.java.name, i.component!!.className); a.finish()
        val f = Robolectric.buildActivity(FahrtActivity::class.java, i).setup().get(); warten { legen(f); karten(f).size >= 4 }; legen(f); assertTrue("Springt zum eigenen Halt", karten(f).any { "Gewählter Halt" in it.contentDescription }); bild(f, "fahrt$n")
        karten(f)[0].performClick(); assertEquals(TafelActivity::class.java.name, shadowOf(f).nextStartedActivity.component!!.className); f.finish()
    }
    @Test fun minutenUndHerkunft() {
        val z = ZoneId.of("Europe/Berlin"); val jetzt = Instant.parse("2026-12-23T09:00:50Z")
        fun a(min: Long) = Abfahrt("x", "RE30", "Frankfurt", Mittel.REGIO, Zeit(Instant.parse("2026-12-23T09:00:00Z").plusSeconds(min * 60), Instant.parse("2026-12-23T09:00:00Z").plusSeconds(min * 60), z), null, null, true, false, emptyList(), "Kassel")
        assertEquals("10:25", Worte.wann(a(25).zeit, "uhr", true, jetzt)); assertEquals("in 25 Min.", Worte.wann(a(25).zeit, "minuten", true, jetzt)); assertEquals("in 25 Minuten", Worte.wann(a(25).zeit, "minuten", false, jetzt))
        assertEquals("in 1 Minute", Worte.wann(a(1).zeit, "minuten", false, jetzt)); assertEquals("jetzt", Worte.wann(a(0).zeit, "minuten", false, jetzt)); assertEquals("in 1 Stunde", Worte.wann(a(60).zeit, "minuten", false, jetzt)); assertEquals("in 1 Std. 25 Min.", Worte.wann(a(85).zeit, "minuten", true, jetzt)); assertEquals("in 2 Stunden und 1 Minute", Worte.wann(a(121).zeit, "minuten", false, jetzt)); assertEquals("23:00", Worte.wann(a(780).zeit, "minuten", false, jetzt)); assertEquals("09:59", Worte.wann(a(-1).zeit, "minuten", false, jetzt))
        assertEquals("10:25, in 25 Minuten", Worte.wann(a(25).zeit, "beides", false, jetzt))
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
            c.app.speicher.zeitanzeige = "minuten"; val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); warten { legen(a); karten(a).isNotEmpty() }; bild(a, "en_umgebung"); val gesehen = ArrayList<String>()
            fun merken(x: android.app.Activity) { gesehen += sichtbar(x).flatMap { listOfNotNull((it as? TextView)?.text?.toString(), it.contentDescription?.toString()) } }
            merken(a); knopf(a, "Settings").performClick(); bild(a, "en_einstellungen"); merken(a)
            knopf(a, "Instructions").performClick(); val anl = shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString(); assertTrue(anl, "Hold it to go straight to the stop selection" in anl && "Arrivals" in anl); a.finish()
            val s = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(s); karten(s).size >= 2 }; assertTrue("language=en" in anfragen.last()); bild(s, "en_tafel"); merken(s); assertTrue(karten(s).any { " to " in it.contentDescription })
            knopf(s, "Arrivals").performClick(); warten { legen(s); karten(s).any { " from " in it.contentDescription } }; bild(s, "en_ankunft"); merken(s)
            karten(s)[0].performClick(); val f = Robolectric.buildActivity(FahrtActivity::class.java, shadowOf(s).nextStartedActivity).setup().get(); warten { legen(f); karten(f).size >= 2 }; bild(f, "en_fahrt"); merken(f); s.finish(); f.finish()
            assertEquals(emptyList<String>(), gesehen.filter { Regex("\\b(Gleis|Steig|nach|aus|Uhr|Stand|Abfahrten|Ankunft|Zurück|später|pünktlich|Meter|Bus und|Haltestelle|Minuten|für|und)\\b").containsMatchIn(it) })
        } finally { RuntimeEnvironment.setQualifiers("de-rDE"); c.app.onConfigurationChanged(c.resources.configuration) }
    }
    @Test fun minutenInBeidenAnsichten() {
        vorlauf = 57; c.app.speicher.zeitanzeige = "beides"
        val s = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { legen(s); karten(s).size >= 3 }
        fun zeigt() = karten(s).map { it.contentDescription.toString() }.also { println(it.take(3)) }
        assertTrue("Abfahrt", zeigt().all { " Minute" in it || " Stunde" in it }); knopf(s, "Ankunft").performClick(); warten { legen(s); karten(s).any { " aus " in it.contentDescription } }
        assertTrue("Ankunft", zeigt().all { " Minute" in it || " Stunde" in it }); s.finish()
    }
    @Test fun hell() { hauptseite("_hell"); c.app.speicher.favoritUmschalten(marburg); unterseiten("_hell") }
    @Test fun dunkel() { RuntimeEnvironment.setQualifiers("+night"); c.app.speicher.ansicht = "dunkel"; c.app.ansichtAnwenden(); hauptseite("_dunkel"); c.app.speicher.favoritUmschalten(marburg); unterseiten("_dunkel") }
    @Test fun ohneStandort() { val a = Robolectric.buildActivity(MainActivity::class.java).setup().get(); assertNotNull(shadowOf(a).nextStartedActivity); a.finish(); val b = Robolectric.buildActivity(MainActivity::class.java).setup().get(); assertTrue(anfragen.isEmpty()); b.finish() }
    @Test fun ohneNetz() { code = "500 Kaputt"; val a = Robolectric.buildActivity(TafelActivity::class.java, TafelActivity.absicht(c, marburg)).setup().get(); warten { sichtbar(a).any { (it as? TextView)?.text == "Keine Verbindung zum Fahrplandienst." } }; a.finish() }
}
