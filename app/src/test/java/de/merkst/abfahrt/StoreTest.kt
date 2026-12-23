package de.merkst.abfahrt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Zeichnet das Symbol für den Play Store, 512 mal 512. Läuft nur, wenn die Umgebungsvariable STORE eine Zieldatei nennt. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "xxxhdpi")
class StoreTest {
    @Test fun symbol() {
        val ziel = System.getenv("STORE") ?: return
        val i = ApplicationProvider.getApplicationContext<App>().getDrawable(R.mipmap.ic_app) as AdaptiveIconDrawable
        // Vom Symbol zeigt Android nur die mittleren zwei Drittel
        val b = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888); val c = Canvas(b); c.translate(-128f, -128f)
        for (d in listOf(i.background, i.foreground)) { d.setBounds(0, 0, 768, 768); d.draw(c) }
        File(ziel).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
