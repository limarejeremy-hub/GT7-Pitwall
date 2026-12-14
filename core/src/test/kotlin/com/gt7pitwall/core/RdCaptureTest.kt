package com.gt7pitwall.core

import com.gt7pitwall.core.blackbox.BlackBoxPack
import com.gt7pitwall.core.diagnostic.RdCapture
import com.gt7pitwall.core.diagnostic.RdPack
import com.gt7pitwall.core.race.JournalEvent
import com.gt7pitwall.core.race.JournalSource
import com.gt7pitwall.core.race.JournalType
import com.gt7pitwall.core.telemetry.ConnectionStatus
import com.gt7pitwall.core.telemetry.GT7Crypto
import com.gt7pitwall.core.telemetry.PacketFormat
import com.gt7pitwall.core.telemetry.TelemetryClient
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Diagnostic R&D : capture en un clic, ZIP unique, échantillons chiffrés inconnus, manifeste vérifié, reprise. */
class RdCaptureTest {
    private val t0 = 1_765_400_000_000L
    private var now = t0
    private fun tmp(): File = Files.createTempDirectory("rd").toFile()
    private val device = BlackBoxPack.Device("0.15.0 test", "7", "SM-F956B", "15", mapOf("voix" to "oui"))
    private val ctx = RdCapture.Context("1.73", RdCapture.Mode.OFFLINE_RACE, "essai 192.168.1.30", "0.15.0 test", "7")

    private fun packet(id: Int, lap: Int = 1, pos: Int = 5, gear: Int = 3, suggested: Int = 15, car: Int = 3607): ByteArray {
        val b = TestPackets.plain(lap = lap, totalLaps = 5, fuel = 50f, speedMps = 40f, packetId = id, size = PacketFormat.C.size)
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putShort(0x84, pos.toShort()).putShort(0x86, 16)
            .put(0x90, ((suggested shl 4) or gear).toByte()).putInt(0x124, car)
        return b
    }

    private fun zipText(z: ZipFile, n: String) = z.getInputStream(assertNotNull(z.getEntry(n), "absent : $n")).readBytes().toString(Charsets.UTF_8)

    /** Capture typique : paquets C, un format inconnu de 400 octets, un paquet connu mais rejeté, changements d'état. */
    private var lastRd: RdCapture? = null

    private fun capture(root: File, stop: Boolean = true): RdCapture.Meta {
        val rd = RdCapture(root, clock = { now }).also { lastRd = it }
        rd.start(ctx)
        rd.onStatus(RdCapture.statusLabel(ConnectionStatus.Searching(null)), now)
        rd.onStatus(RdCapture.statusLabel(ConnectionStatus.Receiving("192.168.1.30", 60, PacketFormat.C)), now)
        rd.onStatus(RdCapture.statusLabel(ConnectionStatus.Receiving("192.168.1.30", 59, PacketFormat.C)), now) // même état : pas de ligne
        var id = 0
        repeat(1_200) {
            now += 16
            val p = packet(++id, lap = if (it < 600) 1 else 2, pos = if (it < 900) 5 else 4, suggested = if (it % 3 == 0) 2 else 15)
            rd.onDatagram(p, p.size, null, now)
            rd.onProcessing(150_000)
            if (id % 200 == 0) Thread.sleep(5)
        }
        // Format inconnu : 400 octets aléatoires, jamais déchiffrés.
        val rnd = Random(4)
        repeat(40) { now += 16; val u = rnd.nextBytes(400); rd.onDatagram(null, u.size, u, now) }
        // Paquet C valide mais présenté comme illisible : l'index doit dire que la clé C déchiffre son en-tête.
        val enc = GT7Crypto.encrypt(packet(9_999), 0x12345678)
        rd.onDatagram(null, enc.size, enc, now)
        rd.event("ERREUR", "échec de lecture vers 10.0.0.2 token=abcdefghijklmnop", now)
        rd.event("BATTERIE", "batterie", now, mapOf("niveau_pct" to "81", "temperature_c" to "33.5"))
        repeat(300) { now += 16; val p = packet(++id, lap = 2, pos = 4); rd.onDatagram(p, p.size, null, now) }
        return if (stop) rd.stop()!! else rd.current!!
    }

    @Test fun oneZipWithEverythingAndAVerifiedManifest() {
        val root = tmp()
        val m = capture(root)
        assertEquals(RdCapture.State.FINISHED, m.state)
        val st = m.stats!!
        assertEquals(1_541L, st.getLong("datagrammes"))
        assertEquals(41L, st.getLong("illisibles"))
        assertEquals(16 + 1, st.getInt("echantillons_chiffres_gardes")) // 16 au plus par taille (400) + 1 (368)
        val session = BlackBoxPack.Course(
            "S1", null,
            listOf(
                JournalEvent(1, t0 + 100, "S1", 1, JournalType.SESSION, JournalSource.SYSTEM, "Début de session : 963 — Sarthe — course"),
                JournalEvent(2, t0 + 5_000, "S1", 1, JournalType.STRATEGY, JournalSource.ENGINE, "Stratégie V515 : approuvée", details = mapOf("plan_retenu" to "1 arrêt")),
                JournalEvent(3, t0 + 6_000, "S1", 1, JournalType.ENGINEER, JournalSource.ENGINE, "Box ce tour."),
            ),
            traceElsewhere = "trace dans raw/telemetry.gt7trace (capture R&D)",
        )
        val res = RdPack.write(File(root, "out/" + RdPack.fileName(m)), m, listOf(session), device)
        assertTrue(res.verification.ok, res.verification.status)
        assertTrue(res.file.name.startsWith("Pitwall_RD_") && res.file.name.endsWith("_GT7-1.73.zip"), res.file.name)
        ZipFile(res.file).use { z ->
            val man = JSONObject(zipText(z, "manifest.json"))
            assertEquals("gt7pitwall-rd", man.getString("format"))
            assertEquals(1_500, man.getInt("traceFrames"))
            val paths = (0 until man.getJSONArray("files").length()).map { man.getJSONArray("files").getJSONObject(it).getString("path") }
            for (p in listOf("context.json", "raw/telemetry.gt7trace", "raw/unknown_encrypted.bin", "raw/unknown_encrypted.json", "formats/formats.json",
                "decoded/telemetry_10hz.csv", "decoded/measured.json", "decoded/field_census.json", "probes/position.txt", "probes/gap_hunter.csv",
                "app/events.jsonl", "app/performance.json", "sessions/01_S1/strategy.jsonl", "sessions/01_S1/radio.jsonl", "sessions/01_S1/timeline.jsonl", "README.md"))
                assertTrue(p in paths, "absent du manifeste : $p")
            // Formats : les deux tailles et le changement.
            val fmt = JSONObject(zipText(z, "formats/formats.json"))
            assertEquals(1_501, fmt.getJSONObject("tailles_recues").getInt("368")) // dont le paquet C présenté comme illisible
            assertEquals(40, fmt.getJSONObject("tailles_recues").getInt("400"))
            assertTrue(fmt.getJSONObject("illisibles_par_taille").has("400"))
            assertTrue(zipText(z, "app/events.jsonl").contains("368 → 400"))
            // Échantillons : aucune clé connue pour le format inconnu, clé C pour le paquet C.
            val unk = JSONObject(zipText(z, "raw/unknown_encrypted.json")).getJSONArray("echantillons")
            val keys400 = (0 until unk.length()).map { unk.getJSONObject(it) }.filter { it.getInt("taille") == 400 }.map { it.getJSONArray("cles_connues_qui_dechiffrent_l_en_tete").length() }
            assertTrue(keys400.all { it == 0 })
            assertTrue((0 until unk.length()).map { unk.getJSONObject(it) }.any { it.getInt("taille") == 368 && it.getJSONArray("cles_connues_qui_dechiffrent_l_en_tete").toString().contains("C") })
            // Recensement : rapport conseillé et voiture 0x124.
            val census = JSONObject(zipText(z, "decoded/field_census.json"))
            assertTrue(census.getJSONObject("voitures_0x124").has("3607"))
            assertTrue(census.getJSONObject("rapport_conseille_quartet_haut_0x90").getInt("2") > 0)
            assertTrue(census.getJSONObject("par_taille").has("368"))
            // Confidentialité : adresses et jetons masqués partout.
            val all = (0 until z.size()).let { z.entries().toList() }.filter { !it.name.endsWith(".gt7trace") && !it.name.endsWith(".bin") }.joinToString { zipText(z, it.name) }
            assertFalse(all.contains("192.168.1.30") || all.contains("10.0.0.2") || all.contains("abcdefghijklmnop"))
            // Performances.
            val perf = JSONObject(zipText(z, "app/performance.json"))
            assertEquals(1_200L, perf.getJSONObject("calcul_moteur_par_paquet").getLong("paquets"))
            assertEquals(1, perf.getInt("erreurs_et_anomalies"))
            assertTrue(zipText(z, "README.md").contains("Course hors ligne") && zipText(z, "README.md").contains("1.73"))
            // La session de course n'embarque pas une seconde copie de la trace.
            assertFalse(paths.any { it.startsWith("sessions/") && it.endsWith(".gt7trace") })
        }
    }

    @Test fun tamperedZipIsRejected() {
        val root = tmp()
        val m = capture(root)
        val res = RdPack.write(File(root, "a.zip"), m, emptyList(), device)
        assertTrue(res.verification.ok, res.verification.status)
        // Réécrire le ZIP en modifiant un fichier sans mettre à jour le manifeste.
        val bad = File(root, "b.zip")
        ZipFile(res.file).use { z ->
            java.util.zip.ZipOutputStream(bad.outputStream()).use { out ->
                for (e in z.entries()) {
                    out.putNextEntry(java.util.zip.ZipEntry(e.name))
                    val data = z.getInputStream(e).readBytes()
                    out.write(if (e.name == "context.json") data + " ".toByteArray() else data)
                    out.closeEntry()
                }
            }
        }
        val v = RdPack.verify(bad)
        assertFalse(v.ok)
        assertTrue(v.problems.any { "context.json" in it })
    }

    @Test fun abruptCloseIsRecoveredAndStillExportable() {
        val root = tmp()
        capture(root, stop = false)
        Thread.sleep(200)
        val again = RdCapture(root, clock = { now })
        val m = again.captures().single()
        assertEquals(RdCapture.State.RECOVERED, m.state)
        val res = RdPack.write(File(root, "r.zip"), m, emptyList(), device)
        assertTrue(res.verification.ok, res.verification.status)
        assertTrue(res.missing.any { "fermeture brutale" in it || "statistiques" in it }, res.missing.toString())
        lastRd?.stop("fin du test") // libère le fil d'écriture de la capture « plantée »
    }

    @Test fun captureWithoutPacketsSaysWhatIsMissing() {
        val root = tmp()
        val rd = RdCapture(root, clock = { now })
        rd.start(ctx.copy(gt7Version = ""))
        now += 5_000
        val m = rd.stop()!!
        val res = RdPack.write(File(root, "e.zip"), m, emptyList(), device)
        assertTrue(res.verification.ok, res.verification.status)
        assertTrue(res.missing.any { "version de GT7" in it })
        assertTrue(res.missing.any { "paquets UDP" in it })
        assertTrue(res.missing.any { "événements de course" in it })
    }

    @Test fun receiveThreadCostStaysSmallForAnHourAt60Hz() {
        val root = tmp()
        val rd = RdCapture(root, clock = { now })
        rd.start(ctx)
        val p = packet(1)
        val n = 216_000
        var spent = 0L
        for (i in 0 until n) {
            now += 16
            val s = System.nanoTime()
            rd.onDatagram(p, p.size, null, now)
            spent += System.nanoTime() - s
            if (i % 200 == 0) Thread.sleep(2)
        }
        val m = rd.stop()!!
        val avgUs = spent / 1_000.0 / n
        assertTrue(avgUs < 50.0, "coût moyen par paquet $avgUs µs")
        assertEquals(0L, m.stats!!.getJSONObject("trace").getLong("dropped"))
        // Paquet identique répété : très compressible ; on vérifie seulement l'ordre de grandeur (< 20 Mo).
        assertTrue(m.trace.length() < 20L * 1_048_576, "trace ${m.trace.length()} octets")
    }

    @Test fun formatScanResultsGoIntoTheZip() {
        val root = tmp()
        val rd = RdCapture(root, clock = { now })
        rd.start(ctx)
        rd.event(RdCapture.SCAN_EVENT, "sonde des formats lancée automatiquement (menus de GT7)", now)
        now += 60_000
        rd.onFormatScan(TelemetryClient.FormatScan(
            running = false, done = 3, total = 32, stopIfOnTrack = true, stoppedOnTrack = true,
            results = listOf(
                TelemetryClient.ProbeResult('A', 120, mapOf(296 to 120), listOf(PacketFormat.A), false),
                TelemetryClient.ProbeResult('B', 0, emptyMap(), emptyList(), false),
                TelemetryClient.ProbeResult('D', 40, mapOf(400 to 40), emptyList(), true),
            ),
        ), now)
        val m = rd.stop()!!
        val res = RdPack.write(File(root, "s.zip"), m, emptyList(), device)
        assertTrue(res.verification.ok, res.verification.status)
        assertFalse(res.missing.any { "sonde des formats" in it }, res.missing.toString())
        ZipFile(res.file).use { z ->
            val sonde = JSONObject(zipText(z, "formats/formats.json")).getJSONArray("sonde_des_formats")
            assertEquals(1 + 1 + 3, sonde.length())
            val summary = sonde.getJSONObject(1)
            assertEquals("arrêtée : voiture en piste", summary.getJSONObject("details").getString("fin"))
            assertTrue("D → 400 octets" in summary.getString("texte"), summary.getString("texte"))
            val d = sonde.getJSONObject(4).getJSONObject("details")
            assertEquals("D", d.getString("heartbeat"))
            assertEquals("400:40", d.getString("tailles"))
            assertEquals("true", d.getString("flux_precedent_encore_actif"))
        }
    }

    @Test fun scanNotLaunchedSaysWhyInTheZip() {
        assertEquals(null, RdCapture.autoScanRefusal(lastPacketAgeMs = 500, onTrack = false, scanBusy = false))
        assertTrue("en piste" in RdCapture.autoScanRefusal(500, onTrack = true, scanBusy = false)!!)
        assertTrue("aucune télémétrie" in RdCapture.autoScanRefusal(null, onTrack = false, scanBusy = false)!!)
        assertTrue("aucune télémétrie" in RdCapture.autoScanRefusal(10_000, onTrack = false, scanBusy = false)!!)
        assertTrue("déjà en cours" in RdCapture.autoScanRefusal(500, onTrack = false, scanBusy = true)!!)
        val root = tmp()
        val rd = RdCapture(root, clock = { now })
        rd.start(ctx)
        rd.event(RdCapture.SCAN_EVENT, "sonde des formats non lancée : " + RdCapture.autoScanRefusal(500, true, false), now)
        val m = rd.stop()!!
        val res = RdPack.write(File(root, "n.zip"), m, emptyList(), device)
        assertTrue(res.missing.any { "sonde des formats" in it && "en piste" in it }, res.missing.toString())
    }

    @Test fun autoScanKeepsEveryLetterAndAReadableWitnessAtLeastEverySixLetters() {
        val auto = TelemetryClient.AUTO_SCAN
        assertEquals(TelemetryClient.DEFAULT_SCAN.toSet(), auto.toSet())
        var gap = 0
        auto.forEach { c -> gap = if (c in "ABC~") 0 else gap + 1; assertTrue(gap <= 6, auto.joinToString("")) }
    }

    @Test fun retentionAndInputCleaning() {
        val root = tmp()
        val rd = RdCapture(root, clock = { now }, limits = RdCapture.Limits(keep = 2))
        repeat(4) { rd.start(ctx); now += 2_000; rd.stop() }
        assertEquals(2, rd.captures().size)
        assertEquals("1.73.1", RdCapture.cleanVersion(" v1.73.1.9 "))
        assertEquals("1.73", RdCapture.cleanVersion("1.73"))
        assertEquals("<adresse masquée> ok", RdCapture.mask("192.168.0.4 ok"))
    }
}
