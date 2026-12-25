package de.merkst.abfahrt

import android.Manifest
import android.app.AlertDialog
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.AppCompatRadioButton
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume

class App : Application() {
    val speicher by lazy { Speicher(this) }
    /** Letzter bekannter Standort, nur im Arbeitsspeicher. */
    var ort: Location? = null
    override fun onCreate() { super.onCreate(); ansichtAnwenden() }
    fun ansichtAnwenden() = AppCompatDelegate.setDefaultNightMode(when (speicher.ansicht) {
        "hell" -> AppCompatDelegate.MODE_NIGHT_NO; "dunkel" -> AppCompatDelegate.MODE_NIGHT_YES; else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    })
}
val Context.app get() = applicationContext as App

/** Ein Listeneintrag mit zwei Zeilen. [gesprochen] liest TalkBack, [kopie] landet in der Zwischenablage. */
data class Zeile(val id: String, val oben: String, val unten: String, val gesprochen: String, val farbe: Int = R.color.schrift, val warnung: String = "", val kopie: String = "$oben\n$unten", val ankunft: Boolean = false)

/** Wohin sich ein Favorit verschieben lässt. TalkBack bietet das im Aktionsmenü an, Halten öffnet dieselbe Auswahl. */
enum class Schub(val text: String) { ERSTER("An die erste Stelle"), HOCH("Nach oben"), RUNTER("Nach unten"), LETZTER("An die letzte Stelle") }

/** Zweizeilige Liste. Aktualisierungen ändern nur, was sich geändert hat, damit TalkBack nicht springt. Mit [schieben] lassen sich die Einträge umsortieren. */
class Liste(private val s: Grundseite, private val was: String, private val schieben: ((String, Schub) -> Unit)? = null, private val tippen: (Int) -> Unit) : ListAdapter<Zeile, Liste.Fach>(object : DiffUtil.ItemCallback<Zeile>() {
    override fun areItemsTheSame(a: Zeile, b: Zeile) = a.id == b.id
    override fun areContentsTheSame(a: Zeile, b: Zeile) = a == b
    override fun getChangePayload(a: Zeile, b: Zeile) = Unit
}) {
    class Fach(val karte: LinearLayout, val oben: TextView, val unten: TextView, val warnung: TextView) : RecyclerView.ViewHolder(karte)
    override fun onCreateViewHolder(p: ViewGroup, t: Int): Fach {
        val o = s.text("", 22f, true); val u = s.text("", 19f); val w = s.text("", 16f).apply { setTextColor(s.getColor(R.color.spaet)) }
        val k = LinearLayout(s).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundResource(R.drawable.karte); setPadding(s.dp(14), s.dp(10), s.dp(14), s.dp(10)); minimumHeight = s.dp(64); isFocusable = true
            for (v in listOf(o, u, w)) { addView(v); v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = s.dp(8) }
        }
        return Fach(k, o, u, w)
    }
    override fun onBindViewHolder(f: Fach, n: Int) {
        val z = getItem(n)
        f.oben.text = z.oben; f.oben.setTextColor(s.getColor(z.farbe)); f.unten.text = z.unten; f.unten.setTextColor(s.getColor(if (z.ankunft) R.color.ankunft_schrift else R.color.schrift))
        // Der Hintergrund setzt eigene Innenabstände zurück
        f.karte.setBackgroundResource(if (z.ankunft) R.drawable.karte_ankunft else R.drawable.karte); f.karte.setPadding(s.dp(14), s.dp(10), s.dp(14), s.dp(10)); f.unten.visibility = if (z.unten.isEmpty()) View.GONE else View.VISIBLE; f.warnung.text = z.warnung; f.warnung.visibility = if (z.warnung.isEmpty()) View.GONE else View.VISIBLE
        f.karte.contentDescription = z.gesprochen
        f.karte.setOnClickListener { f.bindingAdapterPosition.let { p -> if (p >= 0) tippen(p) } }
        ViewCompat.replaceAccessibilityAction(f.karte, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK, was, null)
        val los = schieben ?: return
        var finger = false
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        f.karte.setOnTouchListener { _, t -> finger = t.actionMasked == android.view.MotionEvent.ACTION_DOWN || t.actionMasked == android.view.MotionEvent.ACTION_MOVE; false }
        // Mit dem Finger wird gezogen. TalkBack und andere Bedienhilfen bekommen das Menü
        f.karte.setOnLongClickListener {
            if (finger && !s.getSystemService(android.view.accessibility.AccessibilityManager::class.java).isTouchExplorationEnabled) zieher?.startDrag(f) else menue(z)
            true
        }
        ViewCompat.replaceAccessibilityAction(f.karte, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK, "Verschieben", null)
        for (w in Schub.entries) ViewCompat.addAccessibilityAction(f.karte, w.text) { _, _ -> los(z.id, w); true }
    }
    private var zieher: ItemTouchHelper? = null
    private fun menue(z: Zeile) = AlertDialog.Builder(s).setTitle("${z.oben} verschieben").setItems(Schub.entries.map { it.text }.toTypedArray()) { _, i -> schieben!!(z.id, Schub.entries[i]) }.setNegativeButton("Abbrechen", null).show()

    /** Halten und Ziehen. Wer nur hält und wieder loslässt, bekommt das Menü. [tauschen] setzt den ersten Eintrag an den Platz des zweiten. */
    fun ziehbar(r: RecyclerView, tauschen: (String, String) -> Unit) {
        zieher = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            private var bewegt = false; private var gezogen: Zeile? = null
            override fun isLongPressDragEnabled() = false
            override fun onMove(r: RecyclerView, von: RecyclerView.ViewHolder, zu: RecyclerView.ViewHolder): Boolean {
                val a = currentList.getOrNull(von.bindingAdapterPosition) ?: return false; val b = currentList.getOrNull(zu.bindingAdapterPosition) ?: return false
                bewegt = true; tauschen(a.id, b.id); return true
            }
            override fun onSwiped(h: RecyclerView.ViewHolder, richtung: Int) {}
            override fun onSelectedChanged(h: RecyclerView.ViewHolder?, zustand: Int) {
                super.onSelectedChanged(h, zustand)
                if (zustand == ItemTouchHelper.ACTION_STATE_DRAG && h != null) { bewegt = false; gezogen = currentList.getOrNull(h.bindingAdapterPosition); h.itemView.alpha = .75f }
            }
            override fun clearView(r: RecyclerView, h: RecyclerView.ViewHolder) { super.clearView(r, h); h.itemView.alpha = 1f; if (!bewegt) gezogen?.let { menue(it) }; gezogen = null }
        }).also { it.attachToRecyclerView(r) }
    }
}

/** Aufbau aller Seiten: Logo, Suchfeld mit Optionen, Überschrift, Inhalt, Leiste. In dieser Reihenfolge wischt auch TalkBack. Suchtreffer legen sich über den Inhalt. */
abstract class Grundseite : AppCompatActivity() {
    private val d get() = resources.displayMetrics.density
    fun dp(n: Int) = (n * d).toInt()
    protected lateinit var kopf: TextView
    protected lateinit var stand: TextView
    protected lateinit var mitte: FrameLayout
    protected lateinit var unten: LinearLayout
    protected lateinit var inhalt: FrameLayout
    private lateinit var suchfeld: EditText
    private lateinit var leeren: ImageButton
    private lateinit var optionen: ImageButton
    private lateinit var trefferListe: RecyclerView
    private lateinit var treffer: Liste
    private var gefunden = emptyList<Halt>()
    private var suche: Job? = null
    private var titel = ""
    private val zurueck = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() { suchfeld.setText("") } }

    /** Kennung des Halts, für den die Optionen gelten, oder null für die allgemeine Vorgabe. */
    protected open val optionenFuer: Halt? = null
    protected open fun optionenGeaendert() {}
    /** Was die Kopiertaste liefert. */
    protected abstract fun kopie(): String

    protected fun seite(t: String) {
        titel = t
        suchfeld = EditText(this).apply {
            hint = "Haltestelle suchen"; textSize = 19f; setTextColor(getColor(R.color.schrift)); setHintTextColor(getColor(R.color.schrift_leise)); setBackgroundResource(R.drawable.suchfeld); setPadding(dp(14), 0, dp(14), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_WORDS; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.s_suche, 0, 0, 0); compoundDrawablePadding = dp(8); compoundDrawableTintList = getColorStateList(R.color.schrift_leise)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable) = suchen(e.toString().trim())
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            setOnEditorActionListener { _, _, _ -> tastaturZu(); suchen(text.toString().trim(), sofort = true); true }
        }
        leeren = bildknopf("Suche leeren", R.drawable.s_leeren) { suchfeld.setText("") }.apply { visibility = View.GONE }
        optionen = bildknopf("Verkehrsmittel", R.drawable.s_optionen) { optionenZeigen() }.apply { tooltipText = null }
        val logo = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(ImageView(context).apply { setImageResource(R.drawable.logo_lok) }, LinearLayout.LayoutParams(dp(46), dp(46)))
            addView(text("Abfahrtstafel", 22f, true).apply { setPadding(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ImageView(context).apply { setImageResource(R.drawable.logo_merkst); adjustViewBounds = true }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(18)))
        }
        val zeile = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(suchfeld, LinearLayout.LayoutParams(0, dp(56), 1f)); addView(leeren, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginStart = dp(6) }); addView(optionen, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginStart = dp(6) })
        }
        kopf = text(t, 25f, true).apply { ViewCompat.setAccessibilityHeading(this, true) }
        stand = text("", 16f).apply { setTextColor(getColor(R.color.schrift_leise)); visibility = View.GONE }
        val oben = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(6))
            addView(logo, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)); addView(zeile, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(8) }); addView(kopf); addView(stand)
        }
        mitte = FrameLayout(this); inhalt = FrameLayout(this); treffer = Liste(this, "Abfahrten anzeigen") { i -> startActivity(TafelActivity.absicht(this, gefunden[i])) }
        trefferListe = liste(treffer).apply { visibility = View.GONE }
        mitte.addView(inhalt, MATCH_PARENT, MATCH_PARENT); mitte.addView(trefferListe, MATCH_PARENT, MATCH_PARENT)
        unten = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(6), dp(12), dp(8)) }
        val aussen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isFocusableInTouchMode = true }
        aussen.addView(oben, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)); aussen.addView(mitte, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)); aussen.addView(unten, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        ViewCompat.setOnApplyWindowInsetsListener(aussen) { v, i -> i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()).let { v.setPadding(it.left, it.top, it.right, it.bottom) }; WindowInsetsCompat.CONSUMED }
        setContentView(aussen); title = t
        onBackPressedDispatcher.addCallback(this, zurueck)
    }

    fun text(t: String, gross: Float = 18f, fett: Boolean = false) = TextView(this).apply { text = t; textSize = gross; setTextColor(getColor(R.color.schrift)); if (fett) setTypeface(typeface, Typeface.BOLD) }
    protected fun knopf(t: String, symbol: Int, f: () -> Unit) = android.widget.Button(this).apply {
        text = t; isAllCaps = false; textSize = 18f; setTypeface(typeface, Typeface.BOLD); minHeight = dp(60); setTextColor(getColorStateList(R.color.knopf_schrift)); setBackgroundResource(R.drawable.knopf); stateListAnimator = null
        gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(6), dp(14), dp(6)); compoundDrawablePadding = dp(10)
        setCompoundDrawablesRelativeWithIntrinsicBounds(symbol, 0, 0, 0); compoundDrawableTintList = getColorStateList(R.color.knopf_schrift); setOnClickListener { f() }
    }
    protected fun bildknopf(t: String, symbol: Int, f: () -> Unit) = ImageButton(this).apply { contentDescription = t; tooltipText = t; setImageResource(symbol); imageTintList = getColorStateList(R.color.knopf_schrift); setBackgroundResource(R.drawable.knopf); stateListAnimator = null; setOnClickListener { f() } }
    protected fun liste(a: RecyclerView.Adapter<*>) = RecyclerView(this).apply { layoutManager = LinearLayoutManager(context); adapter = a; clipToPadding = false; setPadding(dp(12), 0, dp(12), dp(8)); setBackgroundColor(getColor(R.color.grund)) }
    protected fun abstand(oben: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10); topMargin = dp(oben) }
    protected fun sagen(t: String) { @Suppress("DEPRECATION") kopf.announceForAccessibility(t) }
    /** Kleiner Hinweis unter der Überschrift, etwa die Uhrzeit des letzten Abrufs. */
    protected fun stand(t: String) { if (stand.text.toString() != t) stand.text = t; stand.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE }
    protected fun oeffnen(url: String) = try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: ActivityNotFoundException) { sagen("Es ist kein Browser installiert.") }
    private fun tastaturZu() = getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(suchfeld.windowToken, 0)
    protected val sucht get() = trefferListe.visibility == View.VISIBLE

    private var gesucht = ""
    private fun suchen(t: String, sofort: Boolean = false) {
        leeren.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
        if (t == gesucht && !sofort) return
        gesucht = t; suche?.cancel(); zurueck.isEnabled = t.isNotEmpty()
        if (t.length < 3) {
            if (sucht) { trefferListe.visibility = View.GONE; inhalt.visibility = View.VISIBLE; kopf.text = titel; suchEnde() }
            return
        }
        suche = lifecycleScope.launch {
            // Erst suchen, wenn das Tippen ruht: Das schont den freien Dienst
            if (!sofort) delay(600)
            val l = try { Quelle.suchen(t, app.speicher.laender, app.ort?.let { it.latitude to it.longitude }) } catch (e: IOException) { kopf.text = "Keine Verbindung zum Fahrplandienst"; sagen(kopf.text.toString()); return@launch }
            gefunden = l; trefferListe.visibility = View.VISIBLE; inhalt.visibility = View.GONE; stand("")
            kopf.text = when (l.size) { 0 -> "Keine Haltestelle gefunden"; 1 -> "Eine Haltestelle gefunden"; else -> "${l.size} Haltestellen gefunden" }
            treffer.submitList(l.map { h -> val n = h.name + if (h.ort.isEmpty()) "" else ", ${h.ort}"; Zeile(h.id, n, Worte.mittel(h), listOf(n, Worte.mittel(h)).filter { it.isNotEmpty() }.joinToString(". ")) })
            sagen(kopf.text.toString())
        }
    }
    protected open fun suchEnde() {}
    protected fun ueberschrift(t: String) { titel = t; if (!sucht) kopf.text = t }

    /** Am Halt stehen nur Verkehrsmittel, die dort vorkommen, sofern das bekannt ist. */
    private fun waehlbar(h: Halt?) = Mittel.entries.filter { h == null || h.mittel.isEmpty() || it in h.mittel }
    protected fun optionenBeschriften() {
        val h = optionenFuer; val wahl = waehlbar(h); val aus = app.speicher.aus(h); val an = wahl.count { it !in aus }
        optionen.contentDescription = "Verkehrsmittel für " + (if (h == null) "alle Haltestellen" else "diese Haltestelle") + if (an == wahl.size) ", alle an" else ", $an von ${wahl.size} an"
    }
    override fun onStart() { super.onStart(); optionenBeschriften() }

    /** Welche Verkehrsmittel erscheinen: ein Schalter je Verkehrsmittel, einer bleibt immer an. Mit Halt gilt das nur dort, sonst als Vorgabe für alle Haltestellen ohne eigene Auswahl. */
    protected fun optionenZeigen(h: Halt? = optionenFuer) {
        val s = app.speicher; val wahl = waehlbar(h); val vorher = s.aus(h); val aus = vorher.intersect(wahl.toSet()).toMutableSet(); if (aus.size == wahl.size) aus.clear()
        val anfang = aus.toSet(); val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(4)) }
        val schalter = wahl.map { m -> SwitchCompat(this).apply {
            text = m.text; textSize = 19f; setTextColor(getColor(R.color.schrift)); minHeight = dp(60); setPadding(dp(12), dp(6), dp(12), dp(6)); setBackgroundResource(R.drawable.karte); switchPadding = dp(12)
            trackDrawable = getDrawable(R.drawable.schalter_bahn); thumbDrawable = getDrawable(R.drawable.schalter_knopf); trackTintList = null; thumbTintList = null; isChecked = m !in aus
            l.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        } }
        schalter.forEachIndexed { i, k ->
            k.setOnCheckedChangeListener { _, an ->
                if (an) aus -= wahl[i]
                else if (aus.size + 1 < wahl.size) aus += wahl[i]
                else { k.isChecked = true; @Suppress("DEPRECATION") k.announceForAccessibility("Mindestens ein Verkehrsmittel bleibt an.") }
            }
            k.setOnLongClickListener { k.isChecked = true; schalter.forEach { if (it !== k) it.isChecked = false }; @Suppress("DEPRECATION") k.announceForAccessibility("Nur ${k.text}"); true }
            ViewCompat.replaceAccessibilityAction(k, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK, "nur dieses Verkehrsmittel zu wählen", null)
        }
        AlertDialog.Builder(this).setTitle(if (h == null) "Verkehrsmittel für alle Haltestellen" else "Verkehrsmittel für ${h.name}")
            .setView(ScrollView(this).apply { addView(l) }).setPositiveButton("Fertig", null).setNeutralButton("Alle einschalten") { _, _ -> aus.clear() }
            .setOnDismissListener { if (aus != anfang) { s.aus(h, aus + (vorher - wahl.toSet())); if (!isDestroyed) { optionenBeschriften(); optionenGeaendert() } } }.show()
    }

    protected fun kopieren() {
        val t = if (sucht) kopf.text.toString() + "\n\n" + treffer.currentList.joinToString("\n\n") { it.kopie } else kopie()
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Abfahrtstafel", t))
        sagen("Liste kopiert.")
        if (android.os.Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(this, "Liste kopiert", android.widget.Toast.LENGTH_SHORT).show()
    }
    protected fun kopierknopf() = knopf("Kopieren", R.drawable.s_kopieren) { kopieren() }
}

class MainActivity : Grundseite() {
    private val namen = listOf("Umgebung", "Favoriten", "Einstellungen")
    private val reiter = ArrayList<TextView>()
    private lateinit var umgebung: LinearLayout
    private lateinit var hinweis: TextView
    private lateinit var erlauben: View
    private lateinit var nahListe: Liste
    private lateinit var favListe: Liste
    private lateinit var favoriten: LinearLayout
    private lateinit var favLeer: TextView
    private lateinit var favRoller: RecyclerView
    private lateinit var optionen: ScrollView
    private lateinit var leiste: LinearLayout
    private var nah = emptyList<Pair<Halt, Int>>()
    private var aktiv = 0
    private var job: Job? = null
    private val erlaubnis = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { orten() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        seite("Haltestellen in der Nähe")
        nahListe = Liste(this, "Abfahrten anzeigen") { startActivity(TafelActivity.absicht(this, nah[it].first)) }
        favListe = Liste(this, "Abfahrten anzeigen", ::schieben) { startActivity(TafelActivity.absicht(this, app.speicher.favoriten()[it])) }
        hinweis = text("").apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }
        erlauben = knopf("Standort freigeben", R.drawable.s_ort) { freigeben() }.apply { visibility = View.GONE }
        umgebung = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(hinweis); addView(erlauben, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { marginStart = dp(12); marginEnd = dp(12) }); addView(liste(nahListe), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)) }
        favLeer = text("Noch keine Favoriten. In einer geöffneten Haltestelle gibt es „Als Favorit merken“.").apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }
        favoriten = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(favLeer); favRoller = liste(favListe); favListe.ziehbar(favRoller) { a, b -> val l = app.speicher.favoriten(); app.speicher.favoritSchieben(l.indexOfFirst { it.id == a }, l.indexOfFirst { it.id == b }); favoritenZeigen() }; addView(favRoller, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)) }
        optionen = einstellungen()
        for (v in listOf(umgebung, favoriten, optionen)) inhalt.addView(v, MATCH_PARENT, MATCH_PARENT)
        leiste = LinearLayout(this).apply {
            addView(knopf("Aktualisieren", R.drawable.s_neu) { orten(ansagen = true) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            addView(kopierknopf(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        }
        unten.addView(leiste, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }); reiterleiste()
        aktiv = b?.getInt("reiter") ?: 0; zeigen(aktiv)
        if (b == null && !darf()) erlaubnis.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) else orten()
    }
    override fun onSaveInstanceState(b: Bundle) { b.putInt("reiter", aktiv); super.onSaveInstanceState(b) }
    override fun onStart() { super.onStart(); favoritenZeigen(); if (erlauben.visibility == View.VISIBLE && darf()) orten() }

    private fun darf() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    private fun freigeben() {
        // Nach zweimaligem Ablehnen fragt Android nicht mehr, dann hilft nur der Weg über die App-Einstellungen
        if (shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)) erlaubnis.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
    private fun melden(t: String, sagen: Boolean = false) { hinweis.text = t; hinweis.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE; if (sagen && t.isNotEmpty()) sagen(t) }

    private fun orten(ansagen: Boolean = false) {
        if (!darf()) { erlauben.visibility = View.VISIBLE; melden("Ohne Standort zeigt die App keine Haltestellen in der Nähe. Die Suche und die Favoriten funktionieren trotzdem."); return }
        erlauben.visibility = View.GONE; job?.cancel()
        job = lifecycleScope.launch {
            if (nah.isEmpty()) melden("Standort wird ermittelt")
            val o = standort() ?: app.ort
            if (o == null) { melden("Der Standort ist gerade nicht verfügbar. Bitte prüfen, ob der Standort in Android eingeschaltet ist.", ansagen); return@launch }
            app.ort = o
            if (nah.isEmpty()) melden("Haltestellen werden geladen")
            try {
                nah = Quelle.umgebung(o.latitude, o.longitude)
                nahListe.submitList(nah.map { (h, m) -> Zeile(h.id, h.name, "${Worte.entfernung(m)}  ${Worte.mittel(h)}", "${h.name}. ${Worte.entfernung(m)}. ${Worte.mittel(h)}") })
                melden(if (nah.isEmpty()) "Im Umkreis von 18 Kilometern gibt es keine Haltestelle." else "")
                if (ansagen) sagen("Aktualisiert.")
            } catch (e: IOException) { melden("Keine Verbindung zum Fahrplandienst.", ansagen) }
        }
    }
    @Suppress("MissingPermission")
    private suspend fun standort(): Location? {
        val lm = getSystemService(LocationManager::class.java)
        val quellen = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).filter { try { it in lm.allProviders && lm.isProviderEnabled(it) } catch (e: IllegalArgumentException) { false } }
        for (q in quellen) {
            val l = withTimeoutOrNull(if (q == LocationManager.GPS_PROVIDER) 20_000 else 8_000) {
                suspendCancellableCoroutine<Location?> { c ->
                    val ab = android.os.CancellationSignal(); c.invokeOnCancellation { ab.cancel() }
                    try { LocationManagerCompat.getCurrentLocation(lm, q, ab, ContextCompat.getMainExecutor(this@MainActivity)) { if (c.isActive) c.resume(it) } } catch (e: SecurityException) { if (c.isActive) c.resume(null) }
                }
            }
            if (l != null) return l
        }
        return quellen.firstNotNullOfOrNull { try { lm.getLastKnownLocation(it) } catch (e: SecurityException) { null } }
    }

    private fun schieben(id: String, w: Schub) {
        // Nach Kennung, nicht nach Platz: Die Anzeige kann beim schnellen Sortieren kurz hinterherhinken
        val s = app.speicher; val l = s.favoriten(); val von = l.indexOfFirst { it.id == id }; val h = l.getOrNull(von) ?: return
        val z = s.favoritSchieben(von, when (w) { Schub.ERSTER -> 0; Schub.HOCH -> von - 1; Schub.RUNTER -> von + 1; Schub.LETZTER -> l.size - 1 })
        if (z == von) { sagen(if (z == 0) "${h.name} steht schon ganz oben." else "${h.name} steht schon ganz unten."); return }
        // Bei einem Schritt bleibt der Fokus auf dem Eintrag. Beim Sprung ans Ende bleibt er an der alten Stelle, damit sich lange Listen zügig sortieren lassen
        val fokus = if (w == Schub.HOCH || w == Schub.RUNTER) z else von
        favoritenZeigen { favRoller.scrollToPosition(fokus); favRoller.post {
            favRoller.findViewHolderForAdapterPosition(fokus)?.itemView?.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            favRoller.postDelayed({ sagen("${h.name}, jetzt Platz ${z + 1} von ${l.size}.") }, 300)
        } }
    }
    private fun favoritenZeigen(danach: (() -> Unit)? = null) {
        val l = app.speicher.favoriten(); favLeer.visibility = if (l.isEmpty()) View.VISIBLE else View.GONE
        favListe.submitList(l.map { h -> val n = h.name + if (h.ort.isEmpty()) "" else ", ${h.ort}"; Zeile(h.id, n, Worte.mittel(h), listOf(n, Worte.mittel(h)).filter { it.isNotEmpty() }.joinToString(". ")) }) { danach?.invoke() }
    }
    private fun zeigen(n: Int) {
        if (n == 1) favoritenZeigen()
        aktiv = n; ueberschrift(listOf("Haltestellen in der Nähe", "Favoriten", "Einstellungen")[n])
        listOf(umgebung, favoriten, optionen).forEachIndexed { i, v -> v.visibility = if (i == n) View.VISIBLE else View.GONE }
        reiter.forEachIndexed { i, r -> r.isSelected = i == n }
        leiste.visibility = if (n == 2) View.GONE else View.VISIBLE; leiste.getChildAt(0).visibility = if (n == 0) View.VISIBLE else View.GONE
    }
    override fun kopie() = kopf.text.toString() + "\n\n" + (if (aktiv == 1) favListe else nahListe).currentList.joinToString("\n\n") { it.kopie }

    private fun reiterleiste() {
        val l = LinearLayout(this)
        listOf(R.drawable.s_umgebung, R.drawable.s_stern, R.drawable.s_einstellungen).forEachIndexed { i, s ->
            val r = TextView(this).apply {
                text = namen[i]; textSize = 15f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER; minHeight = dp(64); setPadding(dp(2), dp(6), dp(2), dp(6)); maxLines = 1
                setTextColor(getColorStateList(R.color.reiter_schrift)); setCompoundDrawablesRelativeWithIntrinsicBounds(0, s, 0, 0); compoundDrawableTintList = getColorStateList(R.color.reiter_schrift)
                setBackgroundResource(R.drawable.reiter); isClickable = true; isFocusable = true; setOnClickListener { zeigen(i) }
            }
            ViewCompat.setAccessibilityDelegate(r, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(v: View, n: AccessibilityNodeInfoCompat) { super.onInitializeAccessibilityNodeInfo(v, n); n.roleDescription = "Reiter ${i + 1} von 3" }
            })
            reiter += r; l.addView(r, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        unten.addView(l)
    }

    private fun zuruecksetzen() {
        val n = app.speicher.eigeneAuswahlen; val b = AlertDialog.Builder(this).setTitle("Verkehrsmittel zurücksetzen")
        if (n == 0) b.setMessage("Es gibt keine individuellen Einstellungen. Für alle Haltestellen gilt bereits die globale Auswahl.").setPositiveButton("OK", null).show()
        else b.setMessage((if (n == 1) "Für eine Haltestelle" else "Für $n Haltestellen") + " wurden individuelle Einstellungen getroffen. Nach dem Zurücksetzen gilt überall die globale Auswahl.")
            .setPositiveButton("Zurücksetzen") { _, _ -> app.speicher.auswahlZuruecksetzen(); sagen("Zurückgesetzt. Für alle Haltestellen gilt die globale Auswahl.") }.setNegativeButton("Abbrechen", null).show()
    }

    private fun einstellungen() = ScrollView(this).apply {
        val l = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(16)) }; addView(l)
        fun titel(t: String) = l.addView(text(t, 21f, true).apply { ViewCompat.setAccessibilityHeading(this, true) }, abstand(6))
        fun wahl(e: List<Pair<String, String>>, jetzt: String, f: (String) -> Unit) = RadioGroup(context).also { g -> l.addView(g, abstand()); for ((w, n) in e) g.addView(AppCompatRadioButton(context).apply {
            id = View.generateViewId(); text = n; textSize = 18f; minHeight = dp(56); setPadding(dp(12), 0, dp(12), 0); setBackgroundResource(R.drawable.karte); isChecked = w == jetzt; setOnClickListener { f(w) }
        }, RadioGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }) }
        titel("Ansicht")
        wahl(listOf("auto" to "Automatisch, wie das Gerät", "hell" to "Hell", "dunkel" to "Dunkel"), app.speicher.ansicht) { app.speicher.ansicht = it; app.ansichtAnwenden() }
        titel("Zeitanzeige")
        wahl(listOf("uhr" to "Uhrzeit", "minuten" to "In wie vielen Minuten", "beides" to "Beides"), app.speicher.zeitanzeige) { app.speicher.zeitanzeige = it }
        titel("Suchgebiet")
        wahl(listOf("de" to "Nur Deutschland", "nachbarn" to "Deutschland und Nachbarländer", "alle" to "Alle verfügbaren Länder"), app.speicher.gebiet) { app.speicher.gebiet = it }
        titel("Verkehrsmittel")
        l.addView(text("Hier lässt sich global für alle Haltestellen wählen, welche Verkehrsmittel angezeigt oder ausgeblendet werden. Alternativ geht das für jeden Halt individuell, mit der Schaltfläche neben dem Suchfeld."), abstand())
        l.addView(knopf("Für alle Haltestellen wählen", R.drawable.s_optionen) { optionenZeigen(null) }, abstand())
        l.addView(text("„Zurücksetzen“ löscht nur die individuellen Einstellungen der einzelnen Haltestellen. Danach gilt für jeden Halt wieder die globale Auswahl. Die Favoriten bleiben erhalten."), abstand())
        l.addView(knopf("Zurücksetzen", R.drawable.s_neu) { zuruecksetzen() }, abstand())
        titel("Datenquelle")
        l.addView(text("Fahrpläne und Echtzeitdaten kommen von Transitous, einem freien Gemeinschaftsprojekt. Es bündelt die offenen Daten der Verkehrsunternehmen. Haltestellen teilweise von OpenStreetMap und Mitwirkenden. Nicht jeder Betreiber liefert Gleise und Verspätungen. Alle Angaben ohne Gewähr."), abstand())
        l.addView(knopf("Quellen und Lizenzen der Daten", R.drawable.s_web) { oeffnen("https://transitous.org/sources/") }, abstand())
        l.addView(knopf("Transitous unterstützen", R.drawable.s_web) { oeffnen("https://transitous.org/donate/") }, abstand())
        l.addView(knopf("OpenStreetMap, Urheberrecht", R.drawable.s_web) { oeffnen("https://www.openstreetmap.org/copyright") }, abstand())
        titel("Mehr")
        l.addView(knopf("merkst.de im Browser öffnen", R.drawable.s_web) { oeffnen("https://merkst.de") }, abstand())
        l.addView(knopf("Datenschutzerklärung", R.drawable.s_web) { oeffnen("https://merkst.de/datenschutzerklaerung/#abfahrtstafel") }, abstand())
        l.addView(knopf("Quelltext der App bei GitHub", R.drawable.s_web) { oeffnen("https://github.com/dl7fos/Abfahrtstafel") }, abstand())
        l.addView(knopf("Über diese App", R.drawable.s_info) { AlertDialog.Builder(context).setTitle("Abfahrtstafel ${BuildConfig.VERSION_NAME}").setMessage(UEBER).setPositiveButton("OK", null).show() }, abstand())
    }
}

/** Abfahrten einer Haltestelle. Frischt sich jede Minute auf, solange die Seite zu sehen ist. */
class TafelActivity : Grundseite() {
    private lateinit var halt: Halt
    private lateinit var liste: Liste
    private lateinit var leer: TextView
    private lateinit var stern: android.widget.Button
    private lateinit var mehr: View
    private var abfahrten = emptyList<Abfahrt>()
    private var weiter: String? = null
    private var seiten = 1
    private var job: Job? = null
    private var ankunft = false
    /** Eine Ansage bleibt offen, bis ein Abruf sie eingelöst hat, auch wenn der Minutentakt dazwischenkommt. */
    private var ansageOffen = false
    private val arten = ArrayList<TextView>()
    private lateinit var rolle: RecyclerView
    override val optionenFuer get() = halt

    override fun onCreate(b: Bundle?) {
        halt = Halt.aus(JSONObject(intent.getStringExtra("halt")!!))
        super.onCreate(b)
        seite(halt.name + if (halt.ort.isEmpty()) "" else ", ${halt.ort}")
        liste = Liste(this, "Fahrt anzeigen") { i -> startActivity(FahrtActivity.absicht(this, abfahrten[i], halt)) }
        leer = text("Abfahrten werden geladen").apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }
        ankunft = b?.getBoolean("ankunft") ?: false
        if (ankunft) leer.text = "Ankünfte werden geladen"
        rolle = liste(liste)
        val wahl = LinearLayout(this).apply { setPadding(dp(12), 0, dp(12), dp(8)) }
        listOf("Abfahrt", "Ankunft").forEachIndexed { i, n ->
            val t = text(n, 19f, true).apply {
                gravity = Gravity.CENTER; minHeight = dp(56); setTextColor(getColorStateList(R.color.reiter_schrift)); setBackgroundResource(R.drawable.reiter)
                isClickable = true; isFocusable = true; setOnClickListener { umschalten(i == 1) }
            }
            arten += t; wahl.addView(t, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        inhalt.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(wahl); addView(leer); addView(rolle, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)) }, MATCH_PARENT, MATCH_PARENT)
        artZeigen()
        stern = knopf("", R.drawable.s_stern) { val ja = app.speicher.favoritUmschalten(halt); sternZeigen(); sagen(if (ja) "Als Favorit gemerkt." else "Aus den Favoriten entfernt.") }
        mehr = knopf("Spätere Fahrten", R.drawable.s_mehr) { seiten++; laden(mehr = true) }
        fun reihe(a: View, z: View) = unten.addView(LinearLayout(this).apply { addView(a, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = dp(4) }); addView(z, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(4) }) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        reihe(stern, mehr); reihe(knopf("Aktualisieren", R.drawable.s_neu) { laden(ansagen = true) }, kopierknopf())
        sternZeigen()
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { if (!sucht) laden(); delay(60_000) } } }
    }
    private fun sternZeigen() { val ja = app.speicher.istFavorit(halt); stern.text = if (ja) "Favorit entfernen" else "Als Favorit merken"; stern.setCompoundDrawablesRelativeWithIntrinsicBounds(if (ja) R.drawable.s_stern else R.drawable.s_stern_leer, 0, 0, 0) }
    override fun optionenGeaendert() { seiten = 1; laden(ansagen = true) }
    override fun onSaveInstanceState(b: Bundle) { b.putBoolean("ankunft", ankunft); super.onSaveInstanceState(b) }
    /** Ankünfte gelten nur für den Moment: Wer die Seite verlässt, sieht danach wieder die Abfahrten. */
    override fun onStop() { if (ankunft && !isChangingConfigurations) { umschalten(false, still = true); ansageOffen = true }; super.onStop() }
    private fun artZeigen() {
        arten.forEachIndexed { i, t -> t.isSelected = (i == 1) == ankunft }
        rolle.setBackgroundColor(getColor(if (ankunft) R.color.ankunft_grund else R.color.grund))
    }
    private fun umschalten(an: Boolean, still: Boolean = false) {
        if (an == ankunft) return
        ankunft = an; seiten = 1; weiter = null; abfahrten = emptyList(); job?.cancel(); artZeigen(); zeigen(); stand("")
        leer.text = if (an) "Ankünfte werden geladen" else "Abfahrten werden geladen"
        if (!still) laden(ansagen = true) else ansageOffen = false
    }
    override fun suchEnde() { laden() }

    private fun laden(ansagen: Boolean = false, mehr: Boolean = false) {
        job?.cancel()
        if (ansagen) ansageOffen = true
        job = lifecycleScope.launch {
            val aus = app.speicher.aus(halt)
            try {
                val vorher = abfahrten.size; val art = ankunft
                if (mehr && weiter != null) { val t = Quelle.abfahrten(halt, aus, weiter, ankunft = art); abfahrten = (abfahrten + t.abfahrten).distinctBy { it.fahrt to it.zeit.plan }; weiter = t.weiter }
                else { val t = Quelle.abfahrten(halt, aus, n = 30 * seiten, ankunft = art); abfahrten = t.abfahrten; weiter = t.weiter }
                zeigen(); stand((if (art) "Ankünfte, " else "Abfahrten, ") + "Stand ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.GERMANY).format(java.util.Date())} Uhr" + if (aus.isEmpty()) "" else ", Auswahl aktiv")
                if (mehr) sagen("${abfahrten.size - vorher} weitere Fahrten.") else if (ansageOffen) sagen((if (art) "Ankünfte." else "Abfahrten.") + if (abfahrten.isEmpty()) " ${leer.text}" else "")
                ansageOffen = false
            } catch (e: IOException) {
                if (abfahrten.isNotEmpty()) zeigen() // Die Minuten zählen auch ohne Netz weiter
                if (abfahrten.isEmpty()) { leer.visibility = View.VISIBLE; leer.text = "Keine Verbindung zum Fahrplandienst." } else stand("Keine Verbindung, Anzeige ist nicht aktuell")
                if (ansageOffen || mehr) sagen("Keine Verbindung zum Fahrplandienst.")
                ansageOffen = false
            }
        }
    }
    private fun zeigen() {
        leer.visibility = if (abfahrten.isEmpty()) View.VISIBLE else View.GONE
        leer.text = "In nächster Zeit ${if (ankunft) "kommt hier nichts an" else "fährt hier nichts"}, oder die Auswahl der Verkehrsmittel ist zu eng."
        mehr.isEnabled = weiter != null
        val anzeige = app.speicher.zeitanzeige; val jetzt = java.time.Instant.now()
        liste.submitList(abfahrten.map { a ->
            val o = Worte.zeile1(a, anzeige, jetzt); val u = Worte.zeile2(a, ankunft)
            // In der Zwischenablage steht immer die Uhrzeit, Minuten wären beim Lesen überholt
            Zeile((if (ankunft) "an" else "ab") + a.fahrt + a.zeit.plan, o, u, Worte.gesprochen(a, ankunft, anzeige, jetzt),
                if (a.ausfall || a.zeit.spaet > 0) R.color.spaet else if (ankunft) R.color.ankunft_schrift else R.color.schrift, a.hinweise.joinToString("\n"), Worte.zeile1(a) + "\n" + u, ankunft)
        })
    }
    override fun kopie() = "${if (ankunft) "Ankünfte" else "Abfahrten"} ${kopf.text}, ${java.text.SimpleDateFormat("d. MMMM yyyy, HH:mm", java.util.Locale.GERMANY).format(java.util.Date())} Uhr\n\n" + liste.currentList.joinToString("\n\n") { it.kopie + if (it.warnung.isEmpty()) "" else "\nHinweis: ${it.warnung}" }

    companion object { fun absicht(c: Context, h: Halt) = Intent(c, TafelActivity::class.java).putExtra("halt", h.json().toString()) }
}

/** Alle Halte einer Fahrt. Antippen zeigt die Abfahrten dort. */
class FahrtActivity : Grundseite() {
    private lateinit var liste: Liste
    private lateinit var leer: TextView
    private lateinit var roller: RecyclerView
    private var fahrt: Fahrt? = null
    private var job: Job? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        seite("${intent.getStringExtra("linie")} nach ${intent.getStringExtra("ziel")}")
        liste = Liste(this, "Abfahrten anzeigen") { i -> fahrt?.let { startActivity(TafelActivity.absicht(this, it.stationen[i].halt)) } }
        leer = text("Fahrt wird geladen").apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }; roller = liste(liste)
        inhalt.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(leer); addView(roller, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)) }, MATCH_PARENT, MATCH_PARENT)
        unten.addView(LinearLayout(this).apply {
            addView(knopf("Aktualisieren", R.drawable.s_neu) { laden(ansagen = true) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }); addView(kopierknopf(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        })
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { if (!sucht) laden(); delay(60_000) } } }
    }
    private fun laden(ansagen: Boolean = false) {
        job?.cancel()
        job = lifecycleScope.launch {
            try {
                val f = Quelle.fahrt(intent.getStringExtra("fahrt")!!); val erstes = fahrt == null; fahrt = f
                leer.text = f.hinweise.joinToString("\n"); leer.visibility = if (f.hinweise.isEmpty()) View.GONE else View.VISIBLE
                stand(listOf(f.betreiber, if (f.echtzeit) "mit Echtzeitdaten" else "nach Fahrplan, ohne Echtzeitdaten").filter { it.isNotEmpty() }.joinToString(", "))
                val hier = f.stationen.indexOfFirst { it.halt.name == intent.getStringExtra("hier") }
                liste.submitList(f.stationen.mapIndexed { i, s ->
                    val z = s.ab ?: s.an; val g = Worte.haltGesprochen(s, f.mittel, f.echtzeit, i == 0, i == f.stationen.lastIndex)
                    Zeile("$i", s.halt.name, Worte.halt1(s, f.mittel, f.echtzeit) + if (i == hier) "  Gewählter Halt" else "", g + if (i == hier) ", Gewählter Halt" else "", if (s.ausfall || (z != null && z.spaet > 0)) R.color.spaet else R.color.schrift, kopie = Worte.halt1(s, f.mittel, f.echtzeit) + "\n" + s.halt.name)
                }) { if (erstes && hier > 1) roller.scrollToPosition(hier) }
                if (ansagen) sagen("Aktualisiert.")
            } catch (e: IOException) { if (fahrt == null) leer.text = "Diese Fahrt lässt sich gerade nicht laden."; if (ansagen) sagen("Keine Verbindung zum Fahrplandienst.") }
        }
    }
    override fun suchEnde() { laden() }
    override fun kopie() = "${kopf.text}\n${stand.text}\n\n" + liste.currentList.joinToString("\n\n") { it.kopie }

    companion object { fun absicht(c: Context, a: Abfahrt, h: Halt) = Intent(c, FahrtActivity::class.java).putExtra("fahrt", a.fahrt).putExtra("linie", a.linie).putExtra("ziel", a.ziel).putExtra("hier", h.name) }
}

private const val UEBER = "Abfahrten in der Nähe, für blinde, sehbehinderte und sehende Menschen. Von merkst.de, Stephan Merk. Kostenlos und ohne Werbung.\n\n" +
    "Datenschutz: Der Standort bleibt auf dem Gerät. Für die Suche nach Haltestellen in der Nähe geht nur eine auf etwa 100 Meter gerundete Angabe an Transitous, bei der Textsuche eine auf etwa einen Kilometer gerundete. Favoriten und Einstellungen verlassen das Gerät nicht.\n\n" +
    "Schrift Source Sans 3, Adobe, SIL Open Font License 1.1. Material Icons und Android-Bibliotheken von Google, Kotlin von JetBrains, Apache-Lizenz 2.0."
