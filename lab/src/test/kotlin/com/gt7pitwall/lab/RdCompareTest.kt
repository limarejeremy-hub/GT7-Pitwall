package com.gt7pitwall.lab

import com.gt7pitwall.core.telemetry.TelemetryTrace
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `lab rd-compare` : un octet nul partout dans A et non nul dans B est signalé, sans signification attribuée. */
class RdCompareTest {
    private fun trace(dir: File, name: String, size: Int, extraOffset: Int?): File {
        val f = File(dir, name)
        DataOutputStream(GZIPOutputStream(f.outputStream())).use { o ->
            TelemetryTrace.writeHeader(o)
            repeat(50) { i ->
                val b = ByteArray(size)
                b[0] = 0x30; b[1] = 0x53; b[2] = 0x37; b[3] = 0x47 // G7S0
                b[0x70] = i.toByte()
                if (extraOffset != null) b[extraOffset] = 1
                TelemetryTrace.writeFrame(o, i * 16, b)
            }
        }
        return f
    }

    @Test fun appearedBytesAndNewSizesAreReported() {
        val dir = Files.createTempDirectory("rdcmp").toFile()
        val a = trace(dir, "a.gt7trace", 368, null)
        val b = trace(dir, "b.gt7trace", 368, 0xD8)
        val o = RdCompare.run(a, b)
        val apparus = o.getJSONObject("par_taille_commune").getJSONObject("368").getJSONArray("octets_apparus_dans_B")
        assertEquals("0xD8", apparus.getString(0))
        val c = trace(dir, "c.gt7trace", 400, null)
        val o2 = RdCompare.run(a, c)
        assertEquals("400", o2.getJSONArray("tailles_seulement_dans_B").getString(0))
        assertTrue(RdCompare.markdown(o).contains("0xD8"))
    }
}
