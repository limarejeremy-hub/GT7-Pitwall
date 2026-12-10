package com.gt7pitwall.app.ui

import android.content.Intent
import androidx.activity.ComponentActivity
import com.gt7pitwall.core.blackbox.BlackBoxPack
import com.gt7pitwall.core.diagnostic.RdCapture
import com.gt7pitwall.core.diagnostic.RdPack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Diagnostic R&D : le ZIP passe par le FileProvider (`rd/exports/`), un seul fichier, relu et vérifié. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RdShareTest {
    @Test fun oneDiagnosticZipIsSharedThroughTheFileProvider() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var now = 1_765_400_000_000L
        val rd = RdCapture(File(activity.filesDir, "rd/captures"), clock = { now })
        rd.start(RdCapture.Context("1.73", RdCapture.Mode.TIME_TRIAL, "", "test", "1"))
        val unknown = ByteArray(400) { (it * 7).toByte() }
        rd.onDatagram(null, unknown.size, unknown, now)
        now += 3_000
        val m = rd.stop()!!
        val res = RdPack.write(File(activity.filesDir, "rd/exports/" + RdPack.fileName(m)), m, emptyList(), BlackBoxPack.Device("test", "1", "Robolectric", "14"))
        assertTrue(res.verification.status, res.verification.ok)

        shareZip(activity, res.file)
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("application/zip", send.type)
        @Suppress("DEPRECATION")
        val uri = send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!
        assertTrue(uri.toString(), uri.toString().endsWith("/rd/" + res.file.name))
        val copy = File(activity.cacheDir, "rd-relu.zip")
        activity.contentResolver.openInputStream(uri)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
        assertTrue(RdPack.verify(copy).ok)
    }
}
