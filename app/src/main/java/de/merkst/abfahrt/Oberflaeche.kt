package de.merkst.abfahrt

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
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
import android.os.PowerManager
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
    /** Die automatische Tafel ist an. Jede eigene Wahl schaltet sie bis zum nächsten Start ab. */
    var automatik = false
    var wache = Wache { speicher.favoritenGezeigt() }
    private val zuSehen = HashSet<Activity>()
    private var weg = false
    internal var geschlossen = 0 // nur für die Tests
    /** Die App öffnet selbst etwas anderes, etwa den Browser oder die Einstellungen von Android. Das zählt nicht als Verlassen. */
    var kurzWeg = false
    /** Zuletzt war die ganze App nicht zu sehen. Die Tafel entscheidet dann neu, statt beim alten Halt zu bleiben. */
    var zurueckgekehrt = false
    override fun onCreate() {
        super.onCreate(); Sprache.laden(this); ansichtAnwenden()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                val erste = zuSehen.isEmpty(); zuSehen += a; if (!erste) return
                if (weg) zurueckgekehrt = true; weg = false; kurzWeg = false
            }
            override fun onActivityStopped(a: Activity) {
                zuSehen -= a; if (zuSehen.isNotEmpty() || a.isChangingConfigurations || a.isFinishing) return
                weg = true
                // Wer mit der Abfahrtstafel startet, soll sie bei jedem Öffnen bekommen. Deshalb schließt sich die App dann beim Verlassen, auch wenn die Automatik gerade abgeschaltet ist. Geht nur der Bildschirm aus, bleibt sie, wo sie ist
                if (speicher.start == "tafel" && !kurzWeg && getSystemService(PowerManager::class.java).isInteractive) { automatik = false; geschlossen++; getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() } }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
    override fun onConfigurationChanged(k: android.content.res.Configuration) { super.onConfigurationChanged(k); Sprache.laden(this) }
    fun ansichtAnwenden() = AppCompatDelegate.setDefaultNightMode(when (speicher.ansicht) {
        "hell" -> AppCompatDelegate.MODE_NIGHT_NO; "dunkel" -> AppCompatDelegate.MODE_NIGHT_YES; else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    })
}
val Context.app get() = applicationContext as App

/** Ein Listeneintrag mit zwei Zeilen. [gesprochen] liest TalkBack, [kopie] landet in der Zwischenablage. */
data class Zeile(val id: String, val oben: String, val unten: String, val gesprochen: String, val farbe: Int = R.color.schrift, val warnung: String = "", val kopie: String = "$oben\n$unten", val ton: Ton = Ton.GRAU)

/** Farbe einer Karte: Haltestellen blau, Abfahrten gelb, alles andere hell. */
enum class Ton(val karte: Int, val zweite: Int) { GRAU(R.drawable.karte, R.color.schrift), GELB(R.drawable.karte_gelb, R.color.gelb_schrift), BLAU(R.drawable.karte_blau, R.color.schrift) }

/** Wohin sich ein Favorit verschieben lässt. TalkBack bietet das im Aktionsmenü an, Halten öffnet dieselbe Auswahl. */
enum class Schub(val deutsch: String) { ERSTER("An die erste Stelle"), HOCH("Nach oben"), RUNTER("Nach unten"), LETZTER("An die letzte Stelle"); val text get() = tr(deutsch) }

/** Zweizeilige Liste. Aktualisierungen ändern nur, was sich geändert hat, damit TalkBack nicht springt. Mit [schieben] lassen sich die Einträge umsortieren, mit [entfernen] herausnehmen. */
class Liste(private val s: Grundseite, private val was: String, private val schieben: ((String, Schub) -> Unit)? = null, private val entfernen: ((String) -> Unit)? = null, private val tippen: (Int) -> Unit) : ListAdapter<Zeile, Liste.Fach>(object : DiffUtil.ItemCallback<Zeile>() {
    override fun areItemsTheSame(a: Zeile, b: Zeile) = a.id == b.id
    override fun areContentsTheSame(a: Zeile, b: Zeile) = a == b
    override fun getChangePayload(a: Zeile, b: Zeile) = Unit
}) {
    /** Aus, solange die Reihenfolge sich von selbst ergibt. Danach die Liste neu aufbauen. */
    var verschiebbar = true
    class Fach(val karte: LinearLayout, val oben: TextView, val unten: TextView, val warnung: TextView, val stern: View?) : RecyclerView.ViewHolder(karte)
    override fun onCreateViewHolder(p: ViewGroup, t: Int): Fach {
        val o = s.text("", 22f, true); val u = s.text("", 19f); val w = s.text("", 16f).apply { setTextColor(s.getColor(R.color.spaet)) }
        // Der Stern ist für Augen und Finger. TalkBack hat dafür die Aktion am Eintrag, damit jede Zeile ein einziges Element bleibt
        val stern = entfernen?.let { ImageButton(s).apply { setImageResource(R.drawable.s_stern); imageTintList = s.getColorStateList(R.color.akzent); setBackgroundResource(R.drawable.stern_grund); tr("Aus Favoriten entfernen").let { t -> contentDescription = t; tooltipText = t }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO } }
        val k = LinearLayout(s).apply {
            gravity = Gravity.CENTER_VERTICAL; setBackgroundResource(R.drawable.karte); minimumHeight = s.dp(64); isFocusable = true
            addView(LinearLayout(s).apply { orientation = LinearLayout.VERTICAL; for (v in listOf(o, u, w)) { addView(v); v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            stern?.let { addView(it, LinearLayout.LayoutParams(s.dp(56), s.dp(56))) }
            layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = s.dp(8) }
        }
        return Fach(k, o, u, w, stern)
    }
    override fun onBindViewHolder(f: Fach, n: Int) {
        val z = getItem(n)
        f.oben.text = z.oben; f.oben.setTextColor(s.getColor(z.farbe)); f.unten.text = z.unten; f.unten.setTextColor(s.getColor(z.ton.zweite))
        // Der Hintergrund setzt eigene Innenabstände zurück
        f.karte.setBackgroundResource(z.ton.karte); f.karte.setPadding(s.dp(14), s.dp(10), s.dp(if (f.stern == null) 14 else 4), s.dp(10)); f.unten.visibility = if (z.unten.isEmpty()) View.GONE else View.VISIBLE; f.warnung.text = z.warnung; f.warnung.visibility = if (z.warnung.isEmpty()) View.GONE else View.VISIBLE
        f.karte.contentDescription = z.gesprochen
        f.karte.setOnClickListener { f.bindingAdapterPosition.let { p -> if (p >= 0) tippen(p) } }
        ViewCompat.replaceAccessibilityAction(f.karte, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK, was, null)
        entfernen?.let { weg ->
            f.stern?.setOnClickListener { currentList.getOrNull(f.bindingAdapterPosition)?.let { weg(it.id) } }
        }
        val los = schieben ?: return
        if (!verschiebbar) { entfernen?.let { weg -> ViewCompat.addAccessibilityAction(f.karte, tr("Aus Favoriten entfernen")) { _, _ -> weg(z.id); true } }; return }
        var finger = false
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        f.karte.setOnTouchListener { _, t -> finger = t.actionMasked == android.view.MotionEvent.ACTION_DOWN || t.actionMasked == android.view.MotionEvent.ACTION_MOVE; false }
        // Mit dem Finger wird gezogen. TalkBack und andere Bedienhilfen bekommen das Menü
        f.karte.setOnLongClickListener {
            if (finger && !s.getSystemService(android.view.accessibility.AccessibilityManager::class.java).isTouchExplorationEnabled) zieher?.startDrag(f) else menue(z)
            true
        }
        ViewCompat.replaceAccessibilityAction(f.karte, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK, if (entfernen == null) tr("Verschieben") else tr("Verschieben oder entfernen"), null)
        for (w in Schub.entries) ViewCompat.addAccessibilityAction(f.karte, w.text) { _, _ -> los(z.id, w); true }
        entfernen?.let { weg -> ViewCompat.addAccessibilityAction(f.karte, tr("Aus Favoriten entfernen")) { _, _ -> weg(z.id); true } }
    }
    private var zieher: ItemTouchHelper? = null
    private fun menue(z: Zeile) = AlertDialog.Builder(s).setTitle(z.oben).setItems((Schub.entries.map { it.text } + listOfNotNull(entfernen?.let { tr("Aus Favoriten entfernen") })).toTypedArray()) { _, i -> Schub.entries.getOrNull(i)?.let { schieben!!(z.id, it) } ?: entfernen!!(z.id) }.setNegativeButton(tr("Abbrechen"), null).show()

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

/** Runde Schaltfläche: tippen geht zurück, halten führt zur Haltestellenauswahl. Beim Halten füllt sich ein Ring, die Beschriftung darunter nennt die zweite Funktion. */
@android.annotation.SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class Zurueckknopf(s: Grundseite, zurueck: () -> Unit, zumStart: () -> Unit) : LinearLayout(s) {
    private var voll = 0f
    private var lauf: android.animation.ValueAnimator? = null
    private val kreis = object : View(s) {
        private val stift = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val pfeil = s.getDrawable(R.drawable.s_zurueck)!!.mutate().apply { setTint(s.getColor(R.color.knopf_text)) }
        private val rund = android.graphics.RectF()
        override fun onDraw(c: android.graphics.Canvas) {
            val m = width / 2f; val dick = s.dp(4).toFloat()
            stift.style = android.graphics.Paint.Style.FILL; stift.color = s.getColor(R.color.knopf); c.drawCircle(m, m, m - dick * 1.75f, stift)
            val h = s.dp(14); pfeil.setBounds((m - h).toInt(), (m - h).toInt(), (m + h).toInt(), (m + h).toInt()); pfeil.draw(c)
            stift.style = android.graphics.Paint.Style.STROKE; stift.strokeWidth = dick; stift.color = s.getColor(R.color.ring)
            rund.set(dick / 2, dick / 2, width - dick / 2, height - dick / 2)
            if (this@Zurueckknopf.isFocused) c.drawOval(rund, stift) else if (voll > 0) c.drawArc(rund, -90f, 360 * voll, false, stift)
        }
    }
    init {
        orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; isClickable = true; isFocusable = true; contentDescription = tr("Zurück, halten für Startseite")
        addView(kreis, LayoutParams(s.dp(56), s.dp(56)))
        addView(s.text(tr("Halten: Start"), 14f, true).apply { gravity = Gravity.CENTER }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        for (i in 0 until childCount) getChildAt(i).importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { zurueck() }
        setOnLongClickListener { zumStart(); true }
        setOnFocusChangeListener { _, _ -> kreis.invalidate() }
        // Der Ring ist voll, wenn Android das Halten erkennt. Ein kurzer Tipp lässt ihn nicht aufblitzen
        setOnTouchListener { _, t ->
            when (t.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { val vorlauf = 120L; lauf = android.animation.ValueAnimator.ofFloat(0f, 1f).apply { startDelay = vorlauf; duration = (android.view.ViewConfiguration.getLongPressTimeout() - vorlauf).coerceAtLeast(100); interpolator = null; addUpdateListener { ring(it.animatedValue as Float) }; start() } }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> leeren()
            }
            false
        }
        ViewCompat.replaceAccessibilityAction(this, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK, tr("zur Haltestellenauswahl"), null)
    }
    internal fun ring(f: Float) { voll = f; kreis.invalidate() }
    private fun leeren() { lauf?.cancel(); lauf = null; ring(0f) }
    override fun onDetachedFromWindow() { leeren(); super.onDetachedFromWindow() }
    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name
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

    protected lateinit var aussen: LinearLayout; private set
    /** Hintergrund der ganzen Seite: blau bei den Haltestellen, sonst weiß. Offene Auswahllisten sind immer weiß. */
    protected var grund = R.color.grund
        set(f) { field = f; faerben(f) }
    private fun faerben(f: Int) { val c = getColor(f); aussen.setBackgroundColor(c); @Suppress("DEPRECATION") window.apply { statusBarColor = c; navigationBarColor = c } }

    /** Eine offene Auswahlliste. Sie liegt über dem Inhalt, die Leiste unten bleibt erreichbar. */
    private class Auswahl(val flaeche: View, val darunter: View, val kopf: CharSequence, val ausloeser: View?, val sucheFehlt: Boolean, val uebernehmen: () -> Unit)
    private var auswahl: Auswahl? = null
    private val auswahlZurueck = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = auswahlSchliessen(fokus = true) }

    /** Zeigt [l] als Auswahlliste mit „Fertig“ und einer zweiten Schaltfläche. Jeder Weg hinaus übernimmt die Auswahl. */
    protected fun auswahlOeffnen(t: String, l: LinearLayout, zweite: String, ausloeser: View?, zweites: () -> Unit, uebernehmen: () -> Unit) {
        auswahlSchliessen(); tastaturZu()
        val sucheFehlt = suche?.isActive == true; if (sucheFehlt) suche?.cancel()
        val zu = flach(knopf(tr("Fertig"), R.drawable.s_haken) {}).apply { setOnClickListener { auswahlSchliessen(fokus = true) } }
        val zwei = flach(knopf(zweite, R.drawable.s_neu) {}).apply { setOnClickListener { zweites(); auswahlSchliessen(fokus = true) } }
        val f = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ScrollView(context).apply { addView(l) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(LinearLayout(context).apply { setPadding(dp(12), dp(6), dp(12), dp(4)); addView(zu, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = dp(4) }); addView(zwei, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(4) }) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val darunter = if (sucht) trefferListe else inhalt
        auswahl = Auswahl(f, darunter, kopf.text, ausloeser, sucheFehlt, uebernehmen)
        darunter.visibility = View.INVISIBLE; mitte.addView(f, MATCH_PARENT, MATCH_PARENT); kopf.text = t; stand.visibility = View.GONE; auswahlZurueck.isEnabled = true; faerben(R.color.grund)
        lesen(kopf)
    }
    /** Schließt eine offene Auswahlliste und übernimmt sie. Mit [fokus] kehrt TalkBack zu der Schaltfläche zurück, die sie geöffnet hat. */
    protected fun auswahlSchliessen(fokus: Boolean = false) {
        val a = auswahl ?: return
        auswahl = null; auswahlZurueck.isEnabled = false
        mitte.removeView(a.flaeche); a.darunter.visibility = View.VISIBLE; kopf.text = a.kopf; stand(stand.text.toString()); faerben(grund)
        a.uebernehmen()
        if (a.sucheFehlt) suchen(suchfeld.text.toString().trim(), sofort = true)
        if (fokus) lesen(a.ausloeser?.takeIf { it.isShown } ?: kopf)
    }
    /** Setzt den Fokus von TalkBack. */
    protected fun lesen(v: View) { v.post { v.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) } }
    /** Jede Schaltfläche schließt zuerst eine offene Auswahl. War es dieselbe, die sie geöffnet hat, bleibt es dabei. */
    private fun getippt(v: View, f: () -> Unit) { val offen = auswahl?.ausloeser; auswahlSchliessen(); if (offen !== v) f() }
    override fun onStop() { auswahlSchliessen(); super.onStop() }

    /** Kennung des Halts, für den die Optionen gelten, oder null für die allgemeine Vorgabe. */
    protected open val optionenFuer: Halt? = null
    protected open fun optionenGeaendert() {}
    /** Was die Kopiertaste liefert. */
    protected abstract fun kopie(): String

    protected fun seite(t: String) {
        titel = t
        suchfeld = EditText(this).apply {
            hint = tr("Durchsuchen"); textSize = 19f; setTextColor(getColor(R.color.schrift)); setHintTextColor(getColor(R.color.schrift_leise)); setBackgroundResource(R.drawable.suchfeld); setPadding(dp(14), 0, dp(14), 0)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_WORDS; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.s_suche, 0, 0, 0); compoundDrawablePadding = dp(8); compoundDrawableTintList = getColorStateList(R.color.schrift_leise)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable) = suchen(e.toString().trim())
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            setOnEditorActionListener { _, _, _ -> tastaturZu(); suchen(text.toString().trim(), sofort = true); true }
        }
        leeren = bildknopf(tr("Suche leeren"), R.drawable.s_leeren) { suchfeld.setText("") }.apply { visibility = View.GONE }
        optionen = bildknopf(tr("Verkehrsmittel"), R.drawable.s_optionen) { optionenZeigen() }.apply { tooltipText = null }
        fun lok() = ImageView(this).apply { setImageResource(R.drawable.logo_lok) }
        fun merkst() = ImageView(this).apply { setImageResource(R.drawable.logo_merkst); adjustViewBounds = true }
        fun schmuck(v: View) = v.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        val logo: View = if (this is MainActivity) schmuck(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(lok(), LinearLayout.LayoutParams(dp(46), dp(46)))
            addView(text("Abfahrtstafel", 22f, true).apply { setPadding(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(merkst(), LinearLayout.LayoutParams(WRAP_CONTENT, dp(18)))
        }) else LinearLayout(this).apply {
            // Auf den Unterseiten: Zurück links, die Lok genau in der Mitte
            gravity = Gravity.CENTER_VERTICAL
            val zurueck = Zurueckknopf(this@Grundseite, { onBackPressedDispatcher.onBackPressed() }) { startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
            addView(FrameLayout(context).apply { addView(zurueck, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL)) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(schmuck(lok()), LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(schmuck(FrameLayout(context).apply { addView(merkst(), FrameLayout.LayoutParams(WRAP_CONTENT, dp(18), Gravity.END or Gravity.CENTER_VERTICAL)) }), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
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
        mitte = FrameLayout(this); inhalt = FrameLayout(this); treffer = Liste(this, tr("Abfahrten anzeigen")) { i -> startActivity(TafelActivity.absicht(this, gefunden[i])) }
        trefferListe = liste(treffer).apply { visibility = View.GONE }
        mitte.addView(inhalt, MATCH_PARENT, MATCH_PARENT); mitte.addView(trefferListe, MATCH_PARENT, MATCH_PARENT)
        trefferListe.setBackgroundColor(getColor(R.color.blau_grund))
        unten = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(6), dp(12), dp(8)) }
        aussen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isFocusableInTouchMode = true
            // Fängt nur den Tastaturfokus ab. TalkBack las hier sonst die Überschrift ein zweites Mal vor
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        aussen.addView(oben, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)); aussen.addView(mitte, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)); aussen.addView(unten, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        ViewCompat.setOnApplyWindowInsetsListener(aussen) { v, i -> i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()).let { v.setPadding(it.left, it.top, it.right, it.bottom) }; WindowInsetsCompat.CONSUMED }
        setContentView(aussen); title = t
        onBackPressedDispatcher.addCallback(this, zurueck); onBackPressedDispatcher.addCallback(this, auswahlZurueck)
    }

    fun text(t: String, gross: Float = 18f, fett: Boolean = false) = TextView(this).apply { text = t; textSize = gross; setTextColor(getColor(R.color.schrift)); if (fett) setTypeface(typeface, Typeface.BOLD) }
    protected fun knopf(t: String, symbol: Int, f: () -> Unit) = android.widget.Button(this).apply {
        text = t; isAllCaps = false; textSize = 18f; setTypeface(typeface, Typeface.BOLD); minHeight = dp(60); setTextColor(getColorStateList(R.color.knopf_schrift)); setBackgroundResource(R.drawable.knopf); stateListAnimator = null
        gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(6), dp(14), dp(6)); compoundDrawablePadding = dp(10)
        setCompoundDrawablesRelativeWithIntrinsicBounds(symbol, 0, 0, 0); compoundDrawableTintList = getColorStateList(R.color.knopf_schrift); setOnClickListener { getippt(it, f) }
    }
    /** Schmal, mit dem Symbol über der Schrift. [voll] nennt TalkBack die ganze Bezeichnung. */
    protected fun turm(t: String, voll: String, symbol: Int, f: () -> Unit) = knopf(t, symbol, f).apply {
        contentDescription = voll; textSize = 14f; minHeight = dp(52); minimumHeight = dp(52); minWidth = 0; minimumWidth = 0; gravity = Gravity.CENTER; setPadding(dp(2), dp(4), dp(2), dp(4)); compoundDrawablePadding = 0; setCompoundDrawablesRelativeWithIntrinsicBounds(0, symbol, 0, 0)
    }
    /** Eine Zeile mit Schalter in den Auswahllisten. */
    protected fun schalter(t: String, an: Boolean, l: LinearLayout) = SwitchCompat(this).apply {
        text = t; textSize = 19f; setTextColor(getColor(R.color.schrift)); minHeight = dp(52); setPadding(dp(12), dp(4), dp(12), dp(4)); setBackgroundResource(R.drawable.karte); switchPadding = dp(12)
        trackDrawable = getDrawable(R.drawable.schalter_bahn); thumbDrawable = getDrawable(R.drawable.schalter_knopf); trackTintList = null; thumbTintList = null; isChecked = an
        l.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
    }
    /** Flacher und kleiner für die Leiste unten, damit die Liste mehr Platz hat. */
    protected fun flach(k: android.widget.Button) = k.apply { textSize = 16f; minHeight = dp(48); minimumHeight = dp(48); setPadding(dp(12), dp(2), dp(8), dp(2)); compoundDrawablePadding = dp(8) }
    protected fun bildknopf(t: String, symbol: Int, f: () -> Unit) = ImageButton(this).apply { contentDescription = t; tooltipText = t; setImageResource(symbol); imageTintList = getColorStateList(R.color.knopf_schrift); setBackgroundResource(R.drawable.knopf); stateListAnimator = null; setOnClickListener { getippt(it, f) } }
    protected fun liste(a: RecyclerView.Adapter<*>) = RecyclerView(this).apply { layoutManager = LinearLayoutManager(context); adapter = a; clipToPadding = false; setPadding(dp(12), 0, dp(12), dp(8)) }
    protected fun abstand(oben: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10); topMargin = dp(oben) }
    protected fun sagen(t: String) { @Suppress("DEPRECATION") kopf.announceForAccessibility(t) }
    /** Kleiner Hinweis unter der Überschrift, etwa die Uhrzeit des letzten Abrufs. */
    protected fun stand(t: String) { if (stand.text.toString() != t) stand.text = t; stand.visibility = if (t.isEmpty() || auswahl != null) View.GONE else View.VISIBLE }
    protected fun oeffnen(url: String) = try { app.kurzWeg = true; startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: ActivityNotFoundException) { sagen(tr("Es ist kein Browser installiert.")) }
    private fun tastaturZu() = getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(suchfeld.windowToken, 0)
    protected val sucht get() = trefferListe.visibility == View.VISIBLE
    /** Gerade läuft eine Suche oder eine Auswahl. Dann darf sich darunter nichts von selbst ändern. */
    protected val beschaeftigt get() = auswahl != null || suchfeld.text.isNotEmpty()
    /** Die drei Reiter der Startseite. */
    protected fun reiterzeile(f: (Int) -> Unit) = LinearLayout(this).apply {
        listOf(tr("Umgebung") to R.drawable.s_umgebung, tr("Favoriten") to R.drawable.s_stern, tr("Einstellungen") to R.drawable.s_einstellungen).forEachIndexed { i, (n, s) ->
            val r = TextView(context).apply {
                text = n; textSize = 14f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER; minHeight = dp(52); setPadding(dp(2), dp(4), dp(2), dp(4)); maxLines = 1
                setTextColor(getColorStateList(R.color.reiter_schrift)); setCompoundDrawablesRelativeWithIntrinsicBounds(0, s, 0, 0); compoundDrawableTintList = getColorStateList(R.color.reiter_schrift)
                setBackgroundResource(R.drawable.reiter); isClickable = true; isFocusable = true; setOnClickListener { f(i) }
            }
            ViewCompat.setAccessibilityDelegate(r, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(v: View, n: AccessibilityNodeInfoCompat) { super.onInitializeAccessibilityNodeInfo(v, n); n.roleDescription = tr("Reiter {0} von 3", i + 1) }
            })
            addView(r, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
    }

    private var gesucht = ""
    private fun suchen(t: String, sofort: Boolean = false) {
        leeren.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
        if (t == gesucht && !sofort) return
        auswahlSchliessen(); gesucht = t; suche?.cancel(); zurueck.isEnabled = t.isNotEmpty()
        if (t.length < 3) {
            if (sucht) { trefferListe.visibility = View.GONE; inhalt.visibility = View.VISIBLE; kopf.text = titel; suchEnde() }
            return
        }
        suche = lifecycleScope.launch {
            // Erst suchen, wenn das Tippen ruht: Das schont den freien Dienst
            if (!sofort) delay(600)
            val l = try { Quelle.suchen(t, app.speicher.laender, app.ort?.let { it.latitude to it.longitude }) } catch (e: IOException) { kopf.text = tr("Keine Verbindung zum Fahrplandienst"); sagen(kopf.text.toString()); return@launch }
            gefunden = l; trefferListe.visibility = View.VISIBLE; inhalt.visibility = View.GONE; stand("")
            kopf.text = when (l.size) { 0 -> tr("Keine Haltestelle gefunden"); 1 -> tr("Eine Haltestelle gefunden"); else -> tr("{0} Haltestellen gefunden", l.size) }
            treffer.submitList(l.map { h -> val n = h.name + if (h.ort.isEmpty()) "" else ", ${h.ort}"; Zeile(h.id, n, Worte.mittel(h), listOf(n, Worte.mittel(h)).filter { it.isNotEmpty() }.joinToString(". "), ton = Ton.BLAU) })
            sagen(kopf.text.toString())
        }
    }
    protected open fun suchEnde() {}
    protected fun ueberschrift(t: String) { titel = t; if (!sucht) kopf.text = t }

    /** Am Halt stehen nur Verkehrsmittel, die dort vorkommen, sofern das bekannt ist. */
    private fun waehlbar(h: Halt?) = Mittel.entries.filter { h == null || h.mittel.isEmpty() || it in h.mittel }
    protected fun optionenBeschriften() {
        val h = optionenFuer; val wahl = waehlbar(h); val aus = app.speicher.aus(h); val an = wahl.count { it !in aus }
        optionen.contentDescription = (if (h == null) tr("Verkehrsmittel für alle Haltestellen") else tr("Verkehrsmittel für diese Haltestelle")).let { if (an == wahl.size) tr("{0}, alle an", it) else tr("{0}, {1} von {2} an", it, an, wahl.size) }
    }
    override fun onStart() { super.onStart(); optionenBeschriften() }

    /** Welche Verkehrsmittel erscheinen: ein Schalter je Verkehrsmittel, einer bleibt immer an. Mit Halt gilt das nur dort, sonst als Vorgabe für alle Haltestellen ohne eigene Auswahl. */
    protected fun optionenZeigen(h: Halt? = optionenFuer, ausloeser: View = optionen) {
        val s = app.speicher; val wahl = waehlbar(h); val vorher = s.aus(h); val aus = vorher.intersect(wahl.toSet()).toMutableSet(); if (aus.size == wahl.size) aus.clear()
        val anfang = aus.toSet(); val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(4)) }
        val schalter = wahl.map { schalter(it.text, it !in aus, l) }
        schalter.forEachIndexed { i, k ->
            k.setOnCheckedChangeListener { _, an ->
                if (an) aus -= wahl[i]
                else if (aus.size + 1 < wahl.size) aus += wahl[i]
                else { k.isChecked = true; @Suppress("DEPRECATION") k.announceForAccessibility(tr("Mindestens ein Verkehrsmittel bleibt an.")) }
            }
            k.setOnLongClickListener { k.isChecked = true; schalter.forEach { if (it !== k) it.isChecked = false }; @Suppress("DEPRECATION") k.announceForAccessibility(tr("Nur {0}", k.text)); true }
            ViewCompat.replaceAccessibilityAction(k, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK, tr("nur dieses Verkehrsmittel zu wählen"), null)
        }
        auswahlOeffnen(if (h == null) tr("Verkehrsmittel für alle Haltestellen") else tr("Verkehrsmittel für {0}", h.name), l, tr("Alle einschalten"), ausloeser, { aus.clear() }) {
            if (aus != anfang) { s.aus(h, aus + (vorher - wahl.toSet())); optionenBeschriften(); optionenGeaendert() }
        }
    }

    protected fun kopieren() {
        val t = if (sucht) kopf.text.toString() + "\n\n" + treffer.currentList.joinToString("\n\n") { it.kopie } else kopie()
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Abfahrtstafel", t))
        sagen(tr("Liste kopiert."))
        if (android.os.Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(this, tr("Liste kopiert"), android.widget.Toast.LENGTH_SHORT).show()
    }
    protected fun kopierknopf() = flach(knopf(tr("Kopieren"), R.drawable.s_kopieren) { kopieren() })
}

class MainActivity : Grundseite() {
    private lateinit var reiter: LinearLayout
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
    private lateinit var rueck: android.widget.Button
    /** Der zuletzt entfernte Favorit mit Platz und Filtern, solange die Liste offen ist. */
    private var entfernt: Triple<Halt, Int, Map<Art, Filter>>? = null
    private var entferntGenutzt = 0L
    /** Das Startbild mit der großen Lok, solange die nächste Haltestelle noch nicht feststeht. */
    private var startbild: View? = null
    private var startJob: Job? = null
    private var gezeigt = emptyList<Halt>()
    private var nah = emptyList<Pair<Halt, Int>>()
    private var aktiv = 0
    private var job: Job? = null
    private val erlaubnis = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { orten() }
    private val genauErlaubnis = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { orten(); if (!genau()) AlertDialog.Builder(this).setMessage(tr("Ohne den genauen Standort startet die App weiter mit den Haltestellen. Freigeben lässt er sich in Android unter „Apps“, „Abfahrtstafel“, „Berechtigungen“.")).setPositiveButton("OK", null).show() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        seite(tr("Haltestellen in der Nähe"))
        nahListe = Liste(this, tr("Abfahrten anzeigen")) { startActivity(TafelActivity.absicht(this, nah[it].first)) }
        favListe = Liste(this, tr("Abfahrten anzeigen"), ::schieben, ::entfernen) { gezeigt.getOrNull(it)?.let { h -> startActivity(TafelActivity.absicht(this, h)) } }
        hinweis = text("").apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }
        erlauben = knopf(tr("Standort freigeben"), R.drawable.s_ort) { freigeben() }.apply { visibility = View.GONE }
        umgebung = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(hinweis); addView(erlauben, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { marginStart = dp(12); marginEnd = dp(12) }); addView(liste(nahListe), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)) }
        favLeer = text(tr("Noch keine Favoriten. In einer geöffneten Haltestelle gibt es „Als Favorit merken“.")).apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }
        favoriten = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(favLeer); favRoller = liste(favListe); favListe.ziehbar(favRoller) { a, b -> val l = app.speicher.favoriten(); app.speicher.favoritSchieben(l.indexOfFirst { it.id == a }, l.indexOfFirst { it.id == b }); favoritenZeigen() }; addView(favRoller, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            rueck = flach(knopf("", R.drawable.s_rueck) { zurueckholen() }).apply { visibility = View.GONE }; addView(rueck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { marginStart = dp(12); marginEnd = dp(12); topMargin = dp(4) }) }
        optionen = einstellungen()
        for (v in listOf(umgebung, favoriten, optionen)) inhalt.addView(v, MATCH_PARENT, MATCH_PARENT)
        leiste = LinearLayout(this).apply {
            addView(flach(knopf(tr("Aktualisieren"), R.drawable.s_neu) { orten(ansagen = true) }), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            addView(kopierknopf(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        }
        unten.addView(leiste, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }); reiter = reiterzeile(::zeigen); unten.addView(reiter)
        val start = app.speicher.start; favListe.verschiebbar = !app.speicher.zuletztOben
        aktiv = b?.getInt("reiter") ?: if (start == "favoriten") 1 else 0; zeigen(aktiv); title = kopf.text
        onBackPressedDispatcher.addCallback(this, startZurueck)
        if (start == "tafel" && genau() && (b == null || b.getBoolean("startet"))) automatik()
        else if (b == null && !darf()) erlaubnis.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) else orten()
    }
    override fun onSaveInstanceState(b: Bundle) { b.putInt("reiter", aktiv); b.putBoolean("startet", startbild != null); super.onSaveInstanceState(b) }
    override fun onStop() { rueckZeigen(null); if (startbild == null) title = kopf.text; super.onStop(); if (startJob?.isActive != true) startbildWeg() }
    override fun onStart() {
        super.onStart(); favoritenZeigen()
        if (startbild == null) { app.automatik = false; if (darf() && (erlauben.visibility == View.VISIBLE || (job?.isActive != true && (nah.isEmpty() || veraltet())))) orten() }
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); if (i.hasExtra("reiter")) { zeigen(i.getIntExtra("reiter", 0)); title = kopf.text } }

    private fun genau() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    /** Wer nach einer Weile zurückkommt, ist oft schon woanders. */
    private fun veraltet() = app.ort.let { it == null || android.os.SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000 > 120_000 }
    private val startZurueck = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = startAbbrechen("") }
    /** Start mit der Abfahrtstafel: Startbild zeigen, den Standort abwarten, die nächste Haltestelle öffnen. Klappt das nicht, geht es mit der Liste weiter. */
    private fun automatik() {
        app.automatik = true; app.wache = Wache { app.speicher.favoritenGezeigt() }
        val bild = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(getColor(R.color.blau_grund)); setPadding(dp(24), dp(24), dp(24), dp(24)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(ImageView(context).apply { setImageResource(R.drawable.logo_lok); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(280), dp(280)))
            addView(text(tr("Standort wird ermittelt"), 25f, true).apply { gravity = Gravity.CENTER; isFocusable = true }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        startbild = bild; aussen.visibility = View.INVISIBLE; title = "Abfahrtstafel"; addContentView(bild, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)); startZurueck.isEnabled = true
        startJob = lifecycleScope.launch {
            var bester: Ort? = null; val fertig = kotlinx.coroutines.CompletableDeferred<Unit>()
            val ortung = Ortung(this@MainActivity) { o -> if (bester.let { it == null || o.genau <= it.genau }) bester = o; if (o.genau <= 60) fertig.complete(Unit) }
            try { if (!ortung.an()) { startAbbrechen(tr("Der Standort ist gerade nicht verfügbar. Bitte prüfen, ob der Standort in Android eingeschaltet ist.")); return@launch }; withTimeoutOrNull(10_000) { fertig.await() } } finally { ortung.aus() }
            val o = bester
            if (o == null || o.genau > Wache.UNGENAU) { startAbbrechen(tr("Der genaue Standort ist noch nicht bekannt.")); return@launch }
            try { app.wache.merken(o, Quelle.stellen(o.lat, o.lon)) } catch (e: IOException) { startAbbrechen(tr("Keine Verbindung zum Fahrplandienst.")); return@launch }
            val h = app.wache.erste(o)
            if (h == null) startAbbrechen(tr("Im Umkreis von einem Kilometer gibt es keine Haltestelle."))
            else { startZurueck.isEnabled = false; startActivity(TafelActivity.absicht(this@MainActivity, h).putExtra("automatik", true).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)) }
        }
    }
    private fun startbildWeg() { val b = startbild ?: return; startbild = null; startZurueck.isEnabled = false; (b.parent as ViewGroup).removeView(b); aussen.visibility = View.VISIBLE; title = kopf.text }
    /** Weiter mit der Haltestellenliste, [grund] steht unter der Überschrift. */
    private fun startAbbrechen(grund: String) { app.automatik = false; startbildWeg(); if (grund.isNotEmpty()) { stand(grund); sagen(grund) }; orten(); startJob?.cancel() }

    private fun darf() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION).any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    private fun freigeben() {
        // Nach zweimaligem Ablehnen fragt Android nicht mehr, dann hilft nur der Weg über die App-Einstellungen
        if (shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)) erlaubnis.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        else { app.kurzWeg = true; startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
    }
    private fun melden(t: String, sagen: Boolean = false) { hinweis.text = t; hinweis.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE; if (sagen && t.isNotEmpty()) sagen(t) }

    private fun orten(ansagen: Boolean = false) {
        if (!darf()) { erlauben.visibility = View.VISIBLE; melden(tr("Ohne Standort zeigt die App keine Haltestellen in der Nähe. Die Suche und die Favoriten funktionieren trotzdem.")); return }
        erlauben.visibility = View.GONE; job?.cancel()
        job = lifecycleScope.launch {
            if (nah.isEmpty()) melden(tr("Standort wird ermittelt"))
            val o = standort() ?: app.ort
            if (o == null) { melden(tr("Der Standort ist gerade nicht verfügbar. Bitte prüfen, ob der Standort in Android eingeschaltet ist."), ansagen); return@launch }
            app.ort = o
            if (nah.isEmpty()) melden(tr("Haltestellen werden geladen"))
            try {
                nah = Quelle.umgebung(o.latitude, o.longitude)
                nahListe.submitList(nah.map { (h, m) -> Zeile(h.id, h.name, "${Worte.entfernung(m)}  ${Worte.mittel(h)}", "${h.name}. ${Worte.entfernung(m)}. ${Worte.mittel(h)}", ton = Ton.BLAU) })
                melden(if (nah.isEmpty()) tr("Im Umkreis von 18 Kilometern gibt es keine Haltestelle.") else "")
                if (aktiv == 0) stand("")
                if (ansagen) sagen(tr("Aktualisiert."))
            } catch (e: IOException) { melden(tr("Keine Verbindung zum Fahrplandienst."), ansagen) }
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
        if (z == von) { sagen(if (z == 0) tr("{0} steht schon ganz oben.", h.name) else tr("{0} steht schon ganz unten.", h.name)); return }
        // Bei einem Schritt bleibt der Fokus auf dem Eintrag. Beim Sprung ans Ende bleibt er an der alten Stelle, damit sich lange Listen zügig sortieren lassen
        val fokus = if (w == Schub.HOCH || w == Schub.RUNTER) z else von
        neuZeigen(fokus, tr("{0}, jetzt Platz {1} von {2}.", h.name, z + 1, l.size))
    }
    /** Zeigt die geänderte Liste, setzt den Fokus auf den Platz [fokus] und sagt danach [ansage]. */
    private fun neuZeigen(fokus: Int, ansage: String) = favoritenZeigen { favRoller.scrollToPosition(fokus.coerceAtLeast(0)); favRoller.post {
        (favRoller.findViewHolderForAdapterPosition(fokus)?.itemView ?: favLeer.takeIf { it.isShown })?.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        favRoller.postDelayed({ sagen(ansage) }, 300)
    } }
    private fun entfernen(id: String) {
        val s = app.speicher; val platz = s.favoriten().indexOfFirst { it.id == id }; val h = s.favoriten().getOrNull(platz) ?: return; val zeile = gezeigt.indexOfFirst { it.id == id }
        val filter = Art.entries.associateWith { s.filter(h, it) }; entferntGenutzt = s.genutzt(h)
        s.favoritUmschalten(h); rueckZeigen(Triple(h, platz, filter))
        neuZeigen(zeile.coerceAtMost(s.favoriten().size - 1), tr("{0} aus den Favoriten entfernt. „Rückgängig“ steht unter der Liste.", h.name))
    }
    private fun zurueckholen() {
        val (h, platz, filter) = entfernt ?: return; val s = app.speicher; rueckZeigen(null)
        if (!s.istFavorit(h)) { s.favoritUmschalten(h); s.favoritSchieben(s.favoriten().size - 1, platz); for ((a, f) in filter) s.filter(h, a, f); if (entferntGenutzt > 0) s.genutzt(h, entferntGenutzt) }
        neuZeigen(s.favoritenGezeigt().indexOfFirst { it.id == h.id }, tr("{0} ist wieder Favorit.", h.name))
    }
    private fun rueckZeigen(e: Triple<Halt, Int, Map<Art, Filter>>?) { entfernt = e; rueck.visibility = if (e == null) View.GONE else View.VISIBLE; if (e != null) rueck.text = tr("Rückgängig: {0}", e.first.name) }
    private fun favoritenZeigen(danach: (() -> Unit)? = null) {
        val l = app.speicher.favoritenGezeigt(); val oben = gezeigt.firstOrNull()?.id; gezeigt = l; favLeer.visibility = if (l.isEmpty()) View.VISIBLE else View.GONE
        favListe.submitList(l.map { h ->
            val n = h.name + if (h.ort.isEmpty()) "" else ", ${h.ort}"; val u = Worte.filter(Art.entries.associateWith { app.speicher.filter(h, it) }).ifEmpty { Worte.mittel(h) }
            Zeile(h.id, n, u, listOf(n, u).filter { it.isNotEmpty() }.joinToString(". "), ton = Ton.BLAU)
        }) { if (danach != null) danach() else if (app.speicher.zuletztOben && oben != l.firstOrNull()?.id) favRoller.scrollToPosition(0) }
    }
    private fun zeigen(n: Int) {
        auswahlSchliessen(); if (n != aktiv) { rueckZeigen(null); stand("") }
        if (n == 1) favoritenZeigen()
        grund = if (n == 2) R.color.grund else R.color.blau_grund
        aktiv = n; ueberschrift(listOf(tr("Haltestellen in der Nähe"), tr("Favoriten"), tr("Einstellungen"))[n])
        listOf(umgebung, favoriten, optionen).forEachIndexed { i, v -> v.visibility = if (i == n) View.VISIBLE else View.GONE }
        for (i in 0 until reiter.childCount) reiter.getChildAt(i).isSelected = i == n
        leiste.visibility = if (n == 2) View.GONE else View.VISIBLE; leiste.getChildAt(0).visibility = if (n == 0) View.VISIBLE else View.GONE
    }
    override fun kopie() = kopf.text.toString() + "\n\n" + (if (aktiv == 1) favListe else nahListe).currentList.joinToString("\n\n") { it.kopie }

    private fun zuruecksetzen() {
        val n = app.speicher.eigeneAuswahlen; val b = AlertDialog.Builder(this).setTitle(tr("Verkehrsmittel zurücksetzen"))
        if (n == 0) b.setMessage(tr("Es gibt keine individuellen Einstellungen. Für alle Haltestellen gilt bereits die globale Auswahl.")).setPositiveButton("OK", null).show()
        else b.setMessage(if (n == 1) tr("Für eine Haltestelle wurden individuelle Einstellungen getroffen. Nach dem Zurücksetzen gilt überall die globale Auswahl.") else tr("Für {0} Haltestellen wurden individuelle Einstellungen getroffen. Nach dem Zurücksetzen gilt überall die globale Auswahl.", n))
            .setPositiveButton(tr("Zurücksetzen")) { _, _ -> app.speicher.auswahlZuruecksetzen(); sagen(tr("Zurückgesetzt. Für alle Haltestellen gilt die globale Auswahl.")) }.setNegativeButton(tr("Abbrechen"), null).show()
    }

    private fun automatikErklaeren() = AlertDialog.Builder(this).setMessage(tr("Die App startet künftig mit der Abfahrtstafel der nächsten Haltestelle und wechselt mit dem Standort. Dabei bleibt der Bildschirm an. Zurück oder Favoriten beenden die Automatik bis zum nächsten Start. Beim Verlassen schließt sich die App. Das gilt, bis unter „Starten mit“ etwas anderes gewählt wird.")).setPositiveButton("OK", null)
        .setOnDismissListener { if (!genau()) genauErlaubnis.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }.show()

    private fun einstellungen() = ScrollView(this).apply {
        val l = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(16)) }; addView(l)
        fun titel(t: String) = l.addView(text(t, 21f, true).apply { ViewCompat.setAccessibilityHeading(this, true) }, abstand(6))
        fun wahl(e: List<Pair<String, String>>, jetzt: String, f: (String) -> Unit) = RadioGroup(context).also { g -> l.addView(g, abstand()); for ((w, n) in e) g.addView(AppCompatRadioButton(context).apply {
            id = View.generateViewId(); text = n; textSize = 18f; minHeight = dp(56); setPadding(dp(12), 0, dp(12), 0); setBackgroundResource(R.drawable.karte); isChecked = w == jetzt; setOnClickListener { f(w) }
        }, RadioGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }) }
        titel(tr("Starten mit"))
        wahl(listOf("haltestellen" to tr("Haltestellen in der Nähe"), "tafel" to tr("Nächste Abfahrtstafel, wechselt mit dem Standort"), "favoriten" to tr("Favoriten")), app.speicher.start) { val neu = it != app.speicher.start; app.speicher.start = it; if (neu && it == "tafel") automatikErklaeren() }
        titel(tr("Reihenfolge der Favoriten"))
        wahl(listOf("eigene" to tr("Eigene Reihenfolge"), "zuletzt" to tr("Zuletzt genutzte oben")), if (app.speicher.zuletztOben) "zuletzt" else "eigene") { w -> app.speicher.zuletztOben = w == "zuletzt"; favListe.verschiebbar = w != "zuletzt"; favRoller.recycledViewPool.clear(); favRoller.adapter = favListe; favoritenZeigen() }
        titel(tr("Ansicht"))
        wahl(listOf("auto" to tr("Automatisch, wie das Gerät"), "hell" to tr("Hell"), "dunkel" to tr("Dunkel")), app.speicher.ansicht) { app.speicher.ansicht = it; app.ansichtAnwenden() }
        titel(tr("Suchgebiet"))
        wahl(listOf("de" to tr("Nur Deutschland"), "nachbarn" to tr("Deutschland und Nachbarländer"), "alle" to tr("Alle verfügbaren Länder")), app.speicher.gebiet) { app.speicher.gebiet = it }
        titel(tr("Verkehrsmittel"))
        l.addView(text(tr("Hier lässt sich global für alle Haltestellen wählen, welche Verkehrsmittel angezeigt oder ausgeblendet werden. Alternativ geht das für jeden Halt individuell, mit der Schaltfläche neben dem Suchfeld.")), abstand())
        lateinit var alleWaehlen: View; alleWaehlen = knopf(tr("Für alle Haltestellen wählen"), R.drawable.s_optionen) { optionenZeigen(null, alleWaehlen) }; l.addView(alleWaehlen, abstand())
        l.addView(text(tr("„Zurücksetzen“ löscht nur die individuellen Einstellungen der einzelnen Haltestellen. Danach gilt für jeden Halt wieder die globale Auswahl. Die Favoriten bleiben erhalten.")), abstand())
        l.addView(knopf(tr("Zurücksetzen"), R.drawable.s_neu) { zuruecksetzen() }, abstand())
        titel(tr("Datenquelle"))
        l.addView(text(tr("Fahrpläne und Echtzeitdaten kommen von Transitous, einem freien Gemeinschaftsprojekt. Es bündelt die offenen Daten der Verkehrsunternehmen. Haltestellen teilweise von OpenStreetMap und Mitwirkenden. Nicht jeder Betreiber liefert Gleise und Verspätungen. Alle Angaben ohne Gewähr.")), abstand())
        l.addView(knopf(tr("Quellen und Lizenzen der Daten"), R.drawable.s_web) { oeffnen("https://transitous.org/sources/") }, abstand())
        l.addView(knopf(tr("Transitous unterstützen"), R.drawable.s_web) { oeffnen("https://transitous.org/donate/") }, abstand())
        l.addView(knopf(tr("OpenStreetMap, Urheberrecht"), R.drawable.s_web) { oeffnen("https://www.openstreetmap.org/copyright") }, abstand())
        titel(tr("Mehr"))
        l.addView(knopf(tr("Anleitung"), R.drawable.s_info) { AlertDialog.Builder(context).setTitle(tr("Anleitung")).setMessage(anleitung()).setPositiveButton("OK", null).show() }, abstand())
        l.addView(knopf(tr("merkst.de im Browser öffnen"), R.drawable.s_web) { oeffnen("https://merkst.de") }, abstand())
        l.addView(knopf(tr("Datenschutzerklärung"), R.drawable.s_web) { oeffnen("https://merkst.de/datenschutzerklaerung/#abfahrtstafel") }, abstand())
        l.addView(knopf(tr("Quelltext der App bei GitHub"), R.drawable.s_web) { oeffnen("https://github.com/dl7fos/Abfahrtstafel") }, abstand())
        l.addView(knopf(tr("Über diese App"), R.drawable.s_info) { AlertDialog.Builder(context).setTitle("Abfahrtstafel ${BuildConfig.VERSION_NAME}").setMessage(ueber()).setPositiveButton("OK", null).show() }, abstand())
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
    /** Bei Favoriten bleiben die Filter gespeichert, sonst gelten sie, solange die Seite offen ist. */
    private val filter = Art.entries.associateWith { Filter.ALLES }.toMutableMap()
    /** Linien und Gleise, die in den Antworten bisher vorkamen. */
    private val bekannt = Art.entries.associateWith { HashSet<String>() }
    private var ohneGleis = 0
    private var listenGeholt = false
    private var listenJob: Job? = null
    private lateinit var filterzeile: LinearLayout
    private val filterKnopf = HashMap<Art, android.widget.Button>()
    private val filterAus = HashMap<Art, View>()
    private val arten = ArrayList<TextView>()
    private lateinit var rolle: RecyclerView
    /** Diese Tafel folgt dem Standort. */
    private var automatik = false
    /** Beim nächsten Standort neu entscheiden, etwa nach dem Entsperren. */
    private var frisch = false
    private var wechselJob: Job? = null
    private var gescheitert = 0L
    private val ortung by lazy { Ortung(this, ::standort) }
    override val optionenFuer get() = halt

    override fun onCreate(b: Bundle?) {
        halt = Halt.aus(JSONObject(b?.getString("halt") ?: intent.getStringExtra("halt")!!))
        automatik = b?.getBoolean("automatik") ?: intent.getBooleanExtra("automatik", false); app.automatik = automatik
        if (!automatik && b == null) app.speicher.genutzt(halt, System.currentTimeMillis())
        super.onCreate(b)
        for (a in Art.entries) filter[a] = b?.getString("filter$a")?.let(Filter::aus) ?: app.speicher.filter(halt, a)
        seite(name())
        liste = Liste(this, tr("Fahrt anzeigen")) { i -> startActivity(FahrtActivity.absicht(this, abfahrten[i], halt)) }
        leer = text(tr("Abfahrten werden geladen")).apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }
        ankunft = b?.getBoolean("ankunft") ?: false
        if (ankunft) leer.text = tr("Ankünfte werden geladen")
        rolle = liste(liste)
        val wahl = LinearLayout(this).apply { setPadding(dp(12), 0, dp(12), dp(8)) }
        listOf(tr("Abfahrt"), tr("Ankunft")).forEachIndexed { i, n ->
            val t = text(n, 18f, true).apply {
                gravity = Gravity.CENTER; minHeight = dp(48); setTextColor(getColorStateList(R.color.reiter_schrift)); setBackgroundResource(R.drawable.reiter)
                isClickable = true; isFocusable = true; setOnClickListener { umschalten(i == 1) }
            }
            arten += t; wahl.addView(t, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        filterzeile = LinearLayout(this).apply { setPadding(dp(12), 0, dp(12), dp(8)) }
        for (a in Art.entries) {
            val k = flach(knopf("", R.drawable.s_optionen) { filterOeffnen(a) }).apply { setBackgroundResource(R.drawable.filter); setTextColor(getColor(R.color.schrift)); compoundDrawableTintList = getColorStateList(R.color.schrift) }
            // Steht nur da, solange der Filter an ist: ein Tipp, und alles ist wieder zu sehen
            val x = bildknopf(if (a == Art.LINIE) tr("Linienfilter ausschalten") else tr("Gleisfilter ausschalten"), R.drawable.s_leeren) { filterSetzen(a, Filter.ALLES) }
            filterKnopf[a] = k; filterAus[a] = x
            filterzeile.addView(k, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }); filterzeile.addView(x, LinearLayout.LayoutParams(dp(48), MATCH_PARENT).apply { marginEnd = dp(3) })
        }
        inhalt.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(wahl); addView(filterzeile); addView(leer); addView(rolle, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)) }, MATCH_PARENT, MATCH_PARENT)
        artZeigen()
        stern = turm(tr("Favorit"), "", R.drawable.s_stern) {
            val ja = app.speicher.favoritUmschalten(halt); if (ja) for ((a, f) in filter) app.speicher.filter(halt, a, f)
            sternZeigen(); sagen(if (ja) tr("Als Favorit gemerkt.") else tr("Aus den Favoriten entfernt."))
        }
        mehr = turm(tr("Später"), tr("Spätere Fahrten"), R.drawable.s_mehr) { laden(mehr = true) }
        unten.addView(LinearLayout(this).apply {
            for (k in listOf(stern, mehr, turm(tr("Neu laden"), tr("Aktualisieren"), R.drawable.s_neu) { neuLaden() }, turm(tr("Kopieren"), tr("Kopieren"), R.drawable.s_kopieren) { kopieren() })) addView(k, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        // Als Startseite braucht die Tafel auch die Wege zu Favoriten und Einstellungen. Jeder davon beendet die Automatik
        if (automatik) { unten.addView(reiterzeile { i -> automatikAus(); startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("reiter", i)) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }); window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); if (b == null && app.wache.unsicher) sagenNachStart(tr("Weitere Haltestellen in der Nähe")) else if (b != null) frisch = true }
        sternZeigen(); filterBeschriften()
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { if (!sucht) laden(); delay(60_000) } } }
    }
    private fun name() = halt.name + if (halt.ort.isEmpty()) "" else ", ${halt.ort}"
    private fun sagenNachStart(t: String) { kopf.postDelayed({ sagen(t) }, 1500) }
    private fun automatikAus() { automatik = false; app.automatik = false; ortung.aus(); window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    override fun onStart() {
        super.onStart()
        if (automatik && !app.automatik) automatikAus() // Inzwischen wurde selbst gewählt
        if (automatik) { if (app.zurueckgekehrt) frisch = true; ortung.an() }
        app.zurueckgekehrt = false
    }
    /** Ein neuer Standort. Solange gesucht oder ausgewählt wird, bleibt die Tafel stehen, der nächste Standort kommt gleich. */
    private fun standort(o: Ort) {
        if (!automatik || beschaeftigt || wechselJob?.isActive == true || o.genau > Wache.UNGENAU) return
        val w = app.wache; val neuStart = frisch; val faehrt = !neuStart && w.faehrt(o); if (faehrt && !w.vorausfragen(o)) return
        wechselJob = lifecycleScope.launch {
            if (w.fragen(o)) {
                if (android.os.SystemClock.elapsedRealtime() - gescheitert < 15_000) return@launch
                try { w.merken(o, Quelle.stellen(o.lat, o.lon)); gescheitert = 0 } catch (e: IOException) { gescheitert = android.os.SystemClock.elapsedRealtime(); return@launch }
            }
            if (faehrt || !automatik || beschaeftigt || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            frisch = false; val h = if (neuStart) w.erste(o) else w.weiter(o)
            if (h != null && h.id != halt.id && h.name != halt.name) wechseln(h)
        }
    }
    /** Der Knopf zum Aktualisieren. Folgt die Tafel dem Standort, zählt auch der neu, selbst während der Fahrt. Sonst bleibt die gewählte Haltestelle. */
    private fun neuLaden() {
        if (!automatik) { laden(ansagen = true); return }
        wechselJob?.cancel()
        wechselJob = lifecycleScope.launch {
            val w = app.wache; stand(tr("Standort wird ermittelt"))
            val o = withTimeoutOrNull(8_000) { var x: Ort?; while (true) { x = ortung.jetzt(5_000)?.takeIf { it.genau <= Wache.UNGENAU }; if (x != null) break; delay(250) }; x }
            if (o == null) { laden(); sagen(tr("Der genaue Standort ist noch nicht bekannt.")); return@launch }
            if (w.fragen(o)) try { w.merken(o, Quelle.stellen(o.lat, o.lon)); gescheitert = 0 } catch (e: IOException) { laden(ansagen = true); return@launch }
            if (!automatik) return@launch
            val h = w.erste(o)
            if (h != null && h.id != halt.id && h.name != halt.name) wechseln(h) else laden(ansagen = true)
        }
    }
    /** Zeigt eine andere Haltestelle auf derselben Seite. TalkBack bekommt nur den Namen. */
    private fun wechseln(h: Halt) {
        halt = h; job?.cancel(); listenJob?.cancel(); listenGeholt = false; ankunft = false; seiten = 1; weiter = null; abfahrten = emptyList(); ohneGleis = 0; ansageOffen = false
        for (a in Art.entries) { filter[a] = app.speicher.filter(h, a); bekannt.getValue(a).clear() }
        ueberschrift(name()); artZeigen(); filterBeschriften(); sternZeigen(); optionenBeschriften(); zeigen(); stand(""); leer.text = tr("Abfahrten werden geladen"); rolle.scrollToPosition(0)
        sagen(name()); laden()
    }
    private fun sternZeigen() { val ja = app.speicher.istFavorit(halt); stern.contentDescription = if (ja) tr("Favorit entfernen") else tr("Als Favorit merken"); stern.setCompoundDrawablesRelativeWithIntrinsicBounds(0, if (ja) R.drawable.s_stern else R.drawable.s_stern_leer, 0, 0) }
    override fun optionenGeaendert() { seiten = 1; laden(ansagen = true) }
    override fun onSaveInstanceState(b: Bundle) { b.putBoolean("ankunft", ankunft); b.putString("halt", halt.json().toString()); b.putBoolean("automatik", automatik); for ((a, f) in filter) b.putString("filter$a", f.text()); super.onSaveInstanceState(b) }
    /** Ankünfte gelten nur für den Moment: Wer die Seite verlässt, sieht danach wieder die Abfahrten. */
    override fun onStop() { if (ankunft && !isChangingConfigurations) { umschalten(false, still = true); ansageOffen = true }; ortung.aus(); title = name(); super.onStop() }
    private fun artZeigen() {
        arten.forEachIndexed { i, t -> t.isSelected = (i == 1) == ankunft }
        rolle.setBackgroundColor(getColor(if (ankunft) R.color.grund else R.color.gelb_grund))
    }
    private fun umschalten(an: Boolean, still: Boolean = false) {
        if (an == ankunft) return
        ankunft = an; seiten = 1; weiter = null; abfahrten = emptyList(); job?.cancel(); artZeigen(); zeigen(); stand("")
        leer.text = if (an) tr("Ankünfte werden geladen") else tr("Abfahrten werden geladen")
        if (!still) laden(ansagen = true) else ansageOffen = false
    }
    override fun suchEnde() { laden() }

    /** Ein Filter erscheint erst, wenn es etwas zu wählen gibt. */
    private fun filterBeschriften() {
        for ((a, f) in filter) {
            val k = filterKnopf.getValue(a); k.visibility = if (f.aktiv || (bekannt.getValue(a) - Art.OHNE).size > 1) View.VISIBLE else View.GONE
            k.text = if (f.aktiv) Worte.filter(a, f) else if (a == Art.LINIE) tr("Alle Linien") else tr("Alle Gleise"); k.contentDescription = tr("Filter: {0}", k.text)
            // Mit der Ausschalttaste daneben wird es eng, dann zählt nur der Text
            k.setCompoundDrawablesRelativeWithIntrinsicBounds(if (f.aktiv) 0 else R.drawable.s_optionen, 0, 0, 0)
            filterAus.getValue(a).visibility = if (f.aktiv) View.VISIBLE else View.GONE
        }
        filterzeile.visibility = if (filterKnopf.values.any { it.visibility == View.VISIBLE }) View.VISIBLE else View.GONE
    }
    private fun filterSetzen(a: Art, f: Filter) {
        if (f == filter[a]) return
        filter[a] = f; if (app.speicher.istFavorit(halt)) app.speicher.filter(halt, a, f)
        seiten = 1; weiter = null; abfahrten = emptyList(); job?.cancel(); filterBeschriften(); zeigen(); stand(""); leer.text = if (ankunft) tr("Ankünfte werden geladen") else tr("Abfahrten werden geladen")
        laden(ansagen = true)
    }
    private fun merken(l: List<Abfahrt>) { var neu = false; for ((a, b) in bekannt) for (x in l) if (b.addAll(a.werte(x))) neu = true; if (neu) filterBeschriften() }
    /** Die Tafel selbst reicht oft nur für die nächste Viertelstunde. Für die Listen sieht die App einmal weiter voraus, Bahn und Bus getrennt. */
    private fun filterOeffnen(a: Art) {
        if (listenJob?.isActive == true) return
        if (listenGeholt) { filterWaehlen(a); return }
        sagen(tr("Auswahl wird geladen"))
        listenJob = lifecycleScope.launch {
            val aus = app.speicher.aus(halt)
            try { for (m in listOf(Art.SCHIENE, Mittel.entries.toSet() - Art.SCHIENE)) if (halt.mittel.isEmpty() || halt.mittel.any { it in m }) merken(Quelle.abfahrten(halt, aus + (Mittel.entries - m), n = 120, ankunft = ankunft).abfahrten); listenGeholt = true } catch (e: IOException) { }
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) filterWaehlen(a)
        }
    }
    /** Oben ein Schalter für alle. Bleibt er an, lassen sich einzelne aussortieren. Ist er aus, erscheint nur, was danach eingeschaltet wird. */
    private fun filterWaehlen(a: Art) {
        val f = filter.getValue(a); val werte = a.ordnen(bekannt.getValue(a) + f.werte); var nur = f.nur; var still = false
        val an = werte.filter { !f.aktiv || (it in f.werte) == f.nur }.toMutableSet(); val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(4)) }
        val alle = schalter(if (a == Art.LINIE) tr("Alle Linien") else tr("Alle Gleise"), an.size == werte.size, l).apply { setTypeface(typeface, Typeface.BOLD) }
        val einzeln = werte.map { schalter(a.text(it), it in an, l) }
        fun alle(ein: Boolean) { nur = !ein; still = true; einzeln.forEach { it.isChecked = ein }; still = false; an.clear(); if (ein) an += werte }
        fun abgleichen() { still = true; alle.isChecked = an.size == werte.size; still = false }
        alle.setOnCheckedChangeListener { _, ein -> if (!still) alle(ein) }
        einzeln.forEachIndexed { i, k ->
            k.setOnCheckedChangeListener { _, ein -> if (!still) { if (ein) an += werte[i] else an -= werte[i]; abgleichen() } }
            k.setOnLongClickListener { alle(false); k.isChecked = true; @Suppress("DEPRECATION") k.announceForAccessibility(tr("Nur {0}", k.text)); true }
            ViewCompat.replaceAccessibilityAction(k, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK, tr("nur diesen Eintrag zu wählen"), null)
        }
        auswahlOeffnen(if (a == Art.LINIE) tr("Linien wählen") else tr("Gleise wählen"), l, tr("Zurücksetzen"), filterKnopf.getValue(a), { alle(true) }) {
            // Alles an oder alles aus heißt: kein Filter
            filterSetzen(a, if (an.size == werte.size || an.isEmpty()) Filter.ALLES else Filter(nur, if (nur) an.toSet() else werte.toSet() - an))
        }
    }

    private fun laden(ansagen: Boolean = false, mehr: Boolean = false) {
        job?.cancel()
        if (ansagen) ansageOffen = true
        job = lifecycleScope.launch {
            val aus = app.speicher.aus(halt); val jetzt = filter.toMap(); val gleis = jetzt.getValue(Art.GLEIS); val fort = aus + gleis.unnoetig()
            // Mit einem Filter bleibt von einer Antwort nur ein Teil übrig, deshalb gleich mehr anfordern
            val menge = if (jetzt.values.none { it.aktiv }) 30 else 120
            try {
                val vorher = abfahrten.size; val art = ankunft
                fun passend(l: List<Abfahrt>) = l.filter { a -> jetzt.all { (x, f) -> f.zeigt(x.werte(a)) } }
                fun ohne(l: List<Abfahrt>) = if (!gleis.nur || Art.OHNE in gleis.werte) 0 else l.count { Art.OHNE in Art.GLEIS.werte(it) && jetzt.getValue(Art.LINIE).zeigt(Art.LINIE.werte(it)) }
                if (mehr && weiter != null) {
                    var n = 0
                    do { val t = Quelle.abfahrten(halt, fort, weiter, menge, art); merken(t.abfahrten); abfahrten = (abfahrten + passend(t.abfahrten)).distinctBy { it.fahrt to it.zeit.plan }; ohneGleis += ohne(t.abfahrten); weiter = t.weiter; seiten++; n++ } while (abfahrten.size == vorher && weiter != null && n < 3)
                } else { val t = Quelle.abfahrten(halt, fort, n = (menge * seiten).coerceAtMost(240), ankunft = art); merken(t.abfahrten); abfahrten = passend(t.abfahrten); ohneGleis = ohne(t.abfahrten); weiter = t.weiter }
                zeigen(); stand(tr("{0}, Stand {1} Uhr", if (art) tr("Ankünfte") else tr("Abfahrten"), java.text.SimpleDateFormat("HH:mm", Sprache.ort).format(java.util.Date())).let { if (aus.isEmpty()) it else tr("{0}, Auswahl aktiv", it) } + when (ohneGleis) { 0 -> ""; 1 -> "\n" + tr("Eine Fahrt mit unbekanntem Gleis ist ausgeblendet"); else -> "\n" + tr("{0} Fahrten mit unbekanntem Gleis sind ausgeblendet", ohneGleis) } + if (automatik && app.wache.unsicher) "\n" + tr("Weitere Haltestellen in der Nähe") else "")
                if (mehr) sagen(tr("{0} weitere Fahrten.", abfahrten.size - vorher)) else if (ansageOffen) sagen((if (art) tr("Ankünfte.") else tr("Abfahrten.")) + Worte.filter(jetzt).let { if (it.isEmpty()) "" else " $it." } + if (abfahrten.isEmpty()) " ${leer.text}" else "")
                ansageOffen = false
            } catch (e: IOException) {
                if (abfahrten.isNotEmpty()) zeigen() // Die Minuten zählen auch ohne Netz weiter
                if (abfahrten.isEmpty()) { leer.visibility = View.VISIBLE; leer.text = tr("Keine Verbindung zum Fahrplandienst.") } else stand(tr("Keine Verbindung, Anzeige ist nicht aktuell"))
                if (ansageOffen || mehr) sagen(tr("Keine Verbindung zum Fahrplandienst."))
                ansageOffen = false
            }
        }
    }
    private fun zeigen() {
        leer.visibility = if (abfahrten.isEmpty()) View.VISIBLE else View.GONE
        leer.text = if (filter.values.any { it.aktiv }) tr("Dafür ist in nächster Zeit nichts gemeldet.") else if (ankunft) tr("In nächster Zeit kommt hier nichts an, oder die Auswahl der Verkehrsmittel ist zu eng.") else tr("In nächster Zeit fährt hier nichts, oder die Auswahl der Verkehrsmittel ist zu eng.")
        mehr.isEnabled = weiter != null
        val jetzt = java.time.Instant.now()
        liste.submitList(abfahrten.map { a ->
            val o = Worte.zeile1(a, jetzt); val u = Worte.zeile2(a, ankunft)
            // In der Zwischenablage steht immer die Uhrzeit, Minuten wären beim Lesen überholt
            Zeile((if (ankunft) "an" else "ab") + a.fahrt + a.zeit.plan, o, u, Worte.gesprochen(a, ankunft, jetzt),
                if (a.ausfall || a.zeit.spaet > 0) R.color.spaet else if (ankunft) R.color.schrift else R.color.gelb_schrift, a.hinweise.joinToString("\n"), Worte.zeile1Kopie(a) + "\n" + u, if (ankunft) Ton.GRAU else Ton.GELB)
        })
    }
    override fun kopie() = tr("{0} {1}, {2} Uhr", if (ankunft) tr("Ankünfte") else tr("Abfahrten"), kopf.text.toString() + Worte.filter(filter).let { if (it.isEmpty()) "" else ", $it" }, java.text.SimpleDateFormat(if (Sprache.englisch) "d MMMM yyyy, HH:mm" else "d. MMMM yyyy, HH:mm", Sprache.ort).format(java.util.Date())) + "\n\n" + liste.currentList.joinToString("\n\n") { it.kopie + if (it.warnung.isEmpty()) "" else "\n" + tr("Hinweis: {0}", it.warnung) }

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
        seite(tr("{0} nach {1}", intent.getStringExtra("linie"), intent.getStringExtra("ziel")))
        liste = Liste(this, tr("Abfahrten anzeigen")) { i -> fahrt?.let { startActivity(TafelActivity.absicht(this, it.stationen[i].halt)) } }
        leer = text(tr("Fahrt wird geladen")).apply { setPadding(dp(16), dp(6), dp(16), dp(10)) }; roller = liste(liste)
        inhalt.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(leer); addView(roller, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)) }, MATCH_PARENT, MATCH_PARENT)
        unten.addView(LinearLayout(this).apply {
            addView(flach(knopf(tr("Aktualisieren"), R.drawable.s_neu) { laden(ansagen = true) }), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }); addView(kopierknopf(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        })
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { if (!sucht) laden(); delay(60_000) } } }
    }
    private fun laden(ansagen: Boolean = false) {
        job?.cancel()
        job = lifecycleScope.launch {
            try {
                val f = Quelle.fahrt(intent.getStringExtra("fahrt")!!); val erstes = fahrt == null; fahrt = f
                leer.text = f.hinweise.joinToString("\n"); leer.visibility = if (f.hinweise.isEmpty()) View.GONE else View.VISIBLE
                stand(listOf(f.betreiber, if (f.echtzeit) tr("mit Echtzeitdaten") else tr("nach Fahrplan, ohne Echtzeitdaten")).filter { it.isNotEmpty() }.joinToString(", "))
                val hier = f.stationen.indexOfFirst { it.halt.name == intent.getStringExtra("hier") }
                liste.submitList(f.stationen.mapIndexed { i, s ->
                    val z = s.ab ?: s.an; val g = Worte.haltGesprochen(s, f.mittel, f.echtzeit, i == 0, i == f.stationen.lastIndex)
                    Zeile("$i", s.halt.name, Worte.halt1(s, f.mittel, f.echtzeit) + if (i == hier) "  " + tr("Gewählter Halt") else "", g + if (i == hier) ", " + tr("Gewählter Halt") else "", if (s.ausfall || (z != null && z.spaet > 0)) R.color.spaet else R.color.schrift, kopie = Worte.halt1(s, f.mittel, f.echtzeit) + "\n" + s.halt.name)
                }) { if (erstes && hier > 1) roller.scrollToPosition(hier) }
                if (ansagen) sagen(tr("Aktualisiert."))
            } catch (e: IOException) { if (fahrt == null) leer.text = tr("Diese Fahrt lässt sich gerade nicht laden."); if (ansagen) sagen(tr("Keine Verbindung zum Fahrplandienst.")) }
        }
    }
    override fun suchEnde() { laden() }
    override fun kopie() = "${kopf.text}\n${stand.text}\n\n" + liste.currentList.joinToString("\n\n") { it.kopie }

    companion object { fun absicht(c: Context, a: Abfahrt, h: Halt) = Intent(c, FahrtActivity::class.java).putExtra("fahrt", a.fahrt).putExtra("linie", a.linie).putExtra("ziel", a.ziel).putExtra("hier", h.name) }
}

private fun ueber() = listOf(
    tr("Abfahrten in der Nähe, für blinde, sehbehinderte und sehende Menschen. Von merkst.de, Stephan Merk. Kostenlos und ohne Werbung. Gebaut mit KI."),
    tr("Datenschutz: Der Standort bleibt auf dem Gerät. Für die Suche nach Haltestellen in der Nähe geht nur eine auf etwa 100 Meter gerundete Angabe an Transitous, bei der Textsuche eine auf etwa einen Kilometer gerundete. Favoriten und Einstellungen verlassen das Gerät nicht."),
    tr("Schrift Source Sans 3, Adobe, SIL Open Font License 1.1. Material Icons und Android-Bibliotheken von Google, Kotlin von JetBrains, Apache-Lizenz 2.0."),
).joinToString("\n\n")

private fun anleitung() = listOf(
    tr("Haltestellen: Unter „Umgebung“ stehen die zehn nächsten Haltestellen. Andere findet das Suchfeld ab drei Buchstaben. Antippen öffnet die Tafel einer Haltestelle."),
    tr("Starten mit: In den Einstellungen lässt sich wählen, womit die App beginnt: mit den Haltestellen in der Nähe, mit der nächsten Abfahrtstafel oder mit den Favoriten."),
    tr("Nächste Abfahrtstafel: Die App ermittelt den Standort und öffnet gleich die Tafel der nächsten Haltestelle. Sie wechselt von selbst, sobald eine andere Haltestelle erreicht ist, TalkBack nennt dann den Namen. Während der Fahrt bleibt die Tafel stehen und wechselt erst, wenn Bus oder Bahn an einer Haltestelle hält. Zu Fuß wechselt sie erst beim Stehenbleiben an einer Haltestelle. „Aktualisieren“ ermittelt auch den Standort neu und zeigt sofort die nächste Haltestelle, selbst während der Fahrt. So lässt sich eine Fahrt mitverfolgen. Als Signal zum Aussteigen taugt das nicht: Der Name kommt erst beim Halten, und an Haltestellen ohne Halt bleibt die App still."),
    tr("Automatik beenden: Zurück, die Reiter unten oder eine selbst gewählte Haltestelle beenden die Automatik bis zum nächsten Start der App. Solange sie läuft, bleibt der Bildschirm an, das braucht mehr Akku. Mit dieser Einstellung schließt sich die App beim Verlassen immer ganz, auch wenn die Automatik gerade beendet ist. Das nächste Öffnen beginnt deshalb wieder mit der nächsten Haltestelle. Nach der Ein-Aus-Taste ist die App noch da und sucht neu."),
    tr("Tipp: Favoriten werden bevorzugt. Liegen mehrere Haltestellen dicht beieinander, öffnet sich die Tafel des Favoriten. Bei mehreren Favoriten gilt deren Reihenfolge in der Liste. Ist kein Favorit dabei, steht unter der Überschrift „Weitere Haltestellen in der Nähe“."),
    tr("Grenzen der Automatik: Zwischen hohen Häusern ist der Standort ungenau, dann kann die Nachbarhaltestelle erscheinen. Hält der Bus an einer Ampel neben einer Haltestelle, wechselt die Tafel ebenfalls. Im Tunnel fehlt der Standort, dort bleibt die letzte Tafel stehen. Ohne genauen Standort oder ohne Haltestelle im Umkreis von einem Kilometer erscheint die Haltestellenliste."),
    tr("Abfahrt und Ankunft: Die Tafel zeigt zuerst die Abfahrten. Der Schalter „Ankunft“ zeigt, was ankommt und woher, auch Fahrten, die hier enden. In der hellen Ansicht sind Haltestellen blau, Abfahrten gelb und Ankünfte weiß, die beiden letzten wie bei den Aushängen am Bahnhof. In der dunklen Ansicht haben Abfahrten gelbe Schrift. Nach dem Verlassen der Seite erscheinen wieder die Abfahrten."),
    tr("Fahrt: Antippen eines Eintrags zeigt alle Halte der Fahrt. Jeder Halt führt zu seiner eigenen Tafel."),
    tr("Zurück: Die runde Schaltfläche oben links geht eine Seite zurück. Gedrückt halten führt direkt zur Haltestellenauswahl. Dabei füllt sich ein Ring um die Schaltfläche. Mit TalkBack: doppeltippen und halten."),
    tr("Favoriten: „Als Favorit merken“ steht unten in jeder Tafel. Unter „Favoriten“ lässt sich die Reihenfolge ändern, durch Halten und Ziehen oder mit den Aktionen von TalkBack. Der Stern rechts entfernt einen Favoriten, mit TalkBack geht das ebenfalls über die Aktionen. Danach steht unter der Liste „Rückgängig“."),
    tr("Reihenfolge der Favoriten: In den Einstellungen lässt sie sich umschalten. Mit „Zuletzt genutzte oben“ steht immer der zuletzt geöffnete Favorit an erster Stelle, Verschieben entfällt dann. Von der Automatik geöffnete Tafeln zählen dabei nicht. Zurückgeschaltet auf „Eigene Reihenfolge“ gilt wieder die vorige."),
    tr("Verkehrsmittel: Die Schaltfläche neben dem Suchfeld legt fest, was an einer Haltestelle erscheint. In den Einstellungen geht das für alle Haltestellen."),
    tr("Linien und Gleise: Über der Liste stehen zwei Filter, sobald es mehrere Linien oder Gleise gibt. Jeder öffnet eine Liste mit Schaltern. Ganz oben schaltet einer alle ein oder aus. Bleibt er an, lassen sich einzelne Einträge aussortieren. Ist er aus, erscheint nur, was danach eingeschaltet wird. Halten eines Eintrags wählt nur diesen. „Fertig“, Zurück und jede andere Schaltfläche schließen die Liste und übernehmen die Auswahl. Die Schaltfläche neben einem aktiven Filter schaltet ihn wieder aus. Bei Favoriten bleiben die Filter gespeichert, sonst gelten sie bis zum Verlassen der Tafel. Nicht jeder Betreiber nennt Gleise, dafür gibt es den Eintrag „Gleis unbekannt“."),
    tr("Zeiten: Zu jeder Fahrt steht die Uhrzeit. Bis 90 Minuten im Voraus steht dahinter, wie lange es noch dauert. An anderen Tagen steht der Tag davor, zum Beispiel morgen oder übermorgen."),
).joinToString("\n\n")
