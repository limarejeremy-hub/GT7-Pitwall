package com.gt7pitwall.core.diagnostic

import com.gt7pitwall.core.blackbox.BlackBoxPack
import com.gt7pitwall.core.blackbox.BlackBoxPack.Nature
import com.gt7pitwall.core.telemetry.GT7Crypto
import com.gt7pitwall.core.telemetry.GapHunter
import com.gt7pitwall.core.telemetry.PositionProbe
import com.gt7pitwall.core.telemetry.TelemetryParser
import com.gt7pitwall.core.telemetry.TelemetryTrace
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Assemble le ZIP unique d'une capture R&D ([RdCapture]) : format `gt7pitwall-rd` v1. Tout ce qui est calculé l'est
 * ICI, hors course, à partir de la trace et des fichiers de la capture : la conduite n'en paie jamais le coût.
 *
 * Arborescence :
 * - `README.md`, `manifest.json` (SHA-256, taille, nature de chaque fichier, complétude), `context.json`
 * - `raw/` : `telemetry.gt7trace` (paquets déchiffrés, format GT7PWTR1), `unknown_encrypted.bin` + `.json`
 * - `formats/formats.json` : tailles, heartbeats, changements de format, formats lus dans la trace
 * - `decoded/` : `telemetry_10hz.csv`, `measured.json` (stands, carburant, pneus, positions, coupures),
 *   `field_census.json` (octets jamais nuls / toujours nuls par taille, rapport conseillé, voitures 0x124)
 * - `probes/` : `position.txt` (diagnostic 0x84/0x86), `gap_hunter.csv` (mots inconnus et incertains)
 * - `app/` : `events.jsonl` (connexion, formats, erreurs, anomalies, batterie, mémoire), `performance.json`
 * - `sessions/NN_<session>/` : pour chaque session de course du journal pendant la capture, les fichiers de la boîte
 *   noire (course, chronologie, stratégie, radio de Véga, diagnostics), sans seconde copie de la trace.
 */
object RdPack {
    const val FORMAT = "gt7pitwall-rd"
    const val FORMAT_VERSION = 1

    /** Fichiers toujours présents (vides ou non : leur absence de contenu est dite dans le README). */
    val REQUIRED = listOf("README.md", "context.json", "formats/formats.json", "app/events.jsonl", "app/performance.json")

    data class Result(val file: File, val bytes: Long, val missing: List<String>, val verification: BlackBoxPack.Verification)

    fun fileName(m: RdCapture.Meta, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH'h'mm").withZone(zone).format(Instant.ofEpochMilli(m.startedAtMs))
        val v = m.context.gt7Version.ifEmpty { "GT7inconnu" }.let { if (it.startsWith("GT7")) it else "GT7-$it" }
        return "Pitwall_RD_${t}_${BlackBoxPack.slug(m.context.mode.label)}_$v.zip"
    }

    fun write(
        target: File,
        m: RdCapture.Meta,
        courses: List<BlackBoxPack.Course>,
        device: BlackBoxPack.Device,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        /** Textes de diagnostic de l'application (nom de fichier → contenu), rangés dans `app/` après masquage. */
        extras: Map<String, String> = emptyMap(),
    ): Result {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".part")
        val files = JSONArray()
        val missing = mutableListOf<String>()
        val completeness = JSONArray()
        fun item(name: String, present: Boolean, why: String? = null) {
            completeness.put(JSONObject().put("element", name).put("present", present).put("raison", why ?: JSONObject.NULL))
            if (!present && why != null) missing += "$name : $why"
        }
        // Trace utile seulement si elle contient au moins un paquet (l'en-tête seul ne prouve rien).
        val trace = m.trace.takeIf { f -> f.isFile && f.length() > 0 && runCatching { f.inputStream().use { TelemetryTrace.stream(it) { false } } }.getOrDefault(0) > 0 }
        var frames = 0
        val sessionsJson = JSONArray()
        ZipOutputStream(tmp.outputStream().buffered(64 * 1024)).use { zip ->
            // Contexte (DÉCLARATION du pilote + version de l'application).
            val ctx = JSONObject()
                .put("capture", m.id).put("etat", m.state.name)
                .put("debut", Instant.ofEpochMilli(m.startedAtMs).toString())
                .put("fin", m.endedAtMs?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
                .put("duree_s", m.durationMs / 1000).put("raison_arret", m.stopReason ?: JSONObject.NULL)
                .put("version_gt7_declaree", m.context.gt7Version.ifEmpty { JSONObject.NULL })
                .put("mode_declare", m.context.mode.label).put("note_du_pilote", RdCapture.mask(m.context.note))
                .put("pitwall", JSONObject().put("version", m.context.pitwallVersion).put("build", m.context.pitwallBuild))
                .put("telephone", device.phone ?: JSONObject.NULL).put("android", device.android ?: JSONObject.NULL)
                .put("reglages", JSONObject(device.settings)).put("experimental", JSONObject(device.experimental))
                .put("nature", "DECLARATION (version de GT7, mode, note) ; le reste est lu dans l'application")
            BlackBoxPack.put(zip, "context.json", ctx.toString(2).toByteArray(), files, Nature.DECLARATION, "version de GT7 et mode déclarés, version de Pitwall, téléphone")
            if (m.context.gt7Version.isEmpty()) item("version de GT7", false, "non renseignée au démarrage (la PS5 ne la transmet pas)") else item("version de GT7", true)

            // A. Trace brute (déjà compressée : stockée sans recompression).
            if (trace != null) {
                zip.setLevel(Deflater.NO_COMPRESSION)
                BlackBoxPack.putStream(zip, "raw/telemetry.gt7trace", trace.inputStream().buffered(64 * 1024), files, Nature.MESURE,
                    "paquets GT7 déchiffrés tels quels + heure de réception (GT7PWTR1, rejouable par Pitwall Lab)")
                zip.setLevel(Deflater.DEFAULT_COMPRESSION)
                item("paquets UDP déchiffrés", true)
            } else item("paquets UDP déchiffrés", false, "aucun paquet lisible reçu pendant la capture")

            // B. Échantillons chiffrés inconnus.
            val unk = readUnknown(File(m.dir, RdCapture.UNKNOWN_BIN))
            val illisibles = m.stats?.optLong("illisibles") ?: 0
            if (unk.isNotEmpty()) {
                zip.setLevel(Deflater.NO_COMPRESSION)
                BlackBoxPack.putStream(zip, "raw/unknown_encrypted.bin", File(m.dir, RdCapture.UNKNOWN_BIN).inputStream(), files, Nature.MESURE,
                    "datagrammes que Pitwall ne sait pas déchiffrer, tels que reçus (Int t_ms, Short taille, Short octets gardés, octets)")
                zip.setLevel(Deflater.DEFAULT_COMPRESSION)
                val idx = JSONArray(unk.map { u ->
                    JSONObject().put("t_ms", u.tMs).put("taille", u.size).put("octets_gardes", u.bytes.size)
                        .put("cles_connues_qui_dechiffrent_l_en_tete", JSONArray(GT7Crypto.keysThatDecrypt(u.bytes, u.bytes.size).map { it.label }))
                        .put("sha256", BlackBoxPack.hex(MessageDigest.getInstance("SHA-256").digest(u.bytes)))
                })
                BlackBoxPack.put(zip, "raw/unknown_encrypted.json", JSONObject().put("echantillons", idx)
                    .put("lecture", "« clés connues » vide : aucune des clés A, B, ~, C ne donne l'en-tête G7S0 → format ou clé inconnus (HYPOTHÈSE à étudier, jamais une conclusion)")
                    .toString(2).toByteArray(), files, Nature.CALCUL, "index des échantillons chiffrés et clés connues testées")
                item("échantillons de paquets chiffrés inconnus", true)
            } else item("échantillons de paquets chiffrés inconnus", illisibles == 0L,
                if (illisibles == 0L) null else "$illisibles datagramme(s) illisible(s) mais aucun échantillon gardé")
            if (illisibles == 0L) completeness.put(JSONObject().put("element", "datagrammes illisibles").put("present", false)
                .put("raison", "aucun : tous les datagrammes reçus ont été déchiffrés avec les clés connues"))

            // C. Une lecture de la trace : CSV 10 Hz et événements mesurés (outil de la boîte noire).
            val events = readEvents(File(m.dir, RdCapture.EVENTS))
            var scan: BlackBoxPack.TraceScan? = null
            if (trace != null) {
                scan = BlackBoxPack.TraceScan(m.startedAtMs, m.startedAtMs, emptyList())
                val csv = BlackBoxPack.DigestingEntry(zip, "decoded/telemetry_10hz.csv")
                csv.out.write(BlackBoxPack.TraceScan.CSV_HEADER.toByteArray())
                runCatching { trace.inputStream().use { scan.run(it, csv.out) } }.onFailure { missing += "trace illisible au-delà de ${scan.frames} échantillons" }
                csv.finish(files, Nature.MESURE, "télémétrie décodée à 10 Hz")
                frames = scan.frames
                val measured = JSONObject().put("qualite_du_flux", scan.quality())
                    .put("changements_de_position", JSONArray(scan.positionChanges)).put("immobilisations", JSONArray(scan.stops))
                    .put("ravitaillements", JSONArray(scan.refuels)).put("tours", JSONArray(scan.lapMarks)).put("pneus_par_tour", scan.tyreLaps())
                    .put("lecture", "t_ms depuis le début de la capture ; positions MESURÉES (0x84), leur cause n'est jamais connue")
                BlackBoxPack.put(zip, "decoded/measured.json", measured.toString(2).toByteArray(), files, Nature.MESURE, "événements mesurés dans la trace : stands, carburant, pneus, positions, coupures")
                item("télémétrie décodée", true)
            } else item("télémétrie décodée", false, "pas de trace")

            // D. Sondes rejouées hors course : recensement des champs, diagnostic position, Gap Hunter.
            if (trace != null) {
                val probes = runProbes(trace, m.startedAtMs, zone)
                BlackBoxPack.put(zip, "decoded/field_census.json", probes.census.toString(2).toByteArray(), files, Nature.CALCUL,
                    "octets jamais / toujours nuls par taille, rapport conseillé, voitures 0x124 : base de comparaison entre versions de GT7")
                BlackBoxPack.put(zip, "probes/position.txt", RdCapture.mask(probes.position).toByteArray(), files, Nature.MESURE, "diagnostic position 0x84 / 0x86 (rejoué depuis la trace)")
                BlackBoxPack.put(zip, "probes/gap_hunter.csv", probes.gap.toByteArray(), files, Nature.MESURE, "Gap Hunter : mots inconnus et incertains autour des changements de position et de tour (rejoué)")
                item("diagnostic position", true); item("Gap Hunter", true)
            } else { item("diagnostic position", false, "pas de trace"); item("Gap Hunter", false, "pas de trace") }

            // E. Formats, tailles, heartbeats.
            val fmt = JSONObject()
                .put("tailles_recues", m.stats?.optJSONObject("tailles") ?: JSONObject())
                .put("illisibles_par_taille", m.stats?.optJSONObject("illisibles_par_taille") ?: JSONObject())
                .put("changements_de_taille", m.stats?.optInt("changements_de_taille") ?: 0)
                .put("formats_lus_dans_la_trace", scan?.formats?.let { JSONObject(it) } ?: JSONObject())
                .put("connexion_et_format", JSONArray(events.filter { it.optString("type") in setOf("CONNEXION", "FORMAT") }.take(5_000)))
                .put("sonde_des_formats", JSONArray(events.filter { it.optString("type") == RdCapture.SCAN_EVENT }.take(500)))
                .put("reference", "tailles connues : A 296, B 316, ~ 344, C 368 octets ; toute autre taille est un format inconnu (MESURE de taille, signification INCONNUE)")
            val scanEvents = events.filter { it.optString("type") == RdCapture.SCAN_EVENT }
            if (scanEvents.any { it.optJSONObject("details")?.has("heartbeat") == true }) item("sonde des formats", true)
            else item("sonde des formats", false, scanEvents.lastOrNull()?.optString("texte")?.takeIf { it.isNotEmpty() } ?: "non lancée pendant la capture")
            BlackBoxPack.put(zip, "formats/formats.json", fmt.toString(2).toByteArray(), files, Nature.MESURE, "tailles, heartbeats et changements de format")
            if (m.stats == null) item("statistiques de réception", false, "capture interrompue avant la fin (fermeture brutale) : seuls la trace et les événements sont disponibles")

            // F. Application : événements et performances.
            BlackBoxPack.put(zip, "app/events.jsonl", events.joinToString("\n", postfix = if (events.isEmpty()) "" else "\n") { it.toString() }.toByteArray(), files, Nature.MESURE,
                "connexion, formats, erreurs, anomalies, batterie, mémoire (heure du téléphone)")
            val errors = events.count { it.optString("type") in setOf("ERREUR", "ANOMALIE", "PLANTAGE") }
            val perf = JSONObject()
                .put("calcul_moteur_par_paquet", m.stats?.optJSONObject("calcul_moteur_us") ?: JSONObject.NULL)
                .put("enregistrement", m.stats?.optJSONObject("trace") ?: JSONObject.NULL)
                .put("batterie", JSONArray(events.filter { it.optString("type") == "BATTERIE" }.map { it.optJSONObject("details") ?: JSONObject() }))
                .put("memoire", JSONArray(events.filter { it.optString("type") == "MEMOIRE" }.map { it.optJSONObject("details") ?: JSONObject() }))
                .put("erreurs_et_anomalies", errors)
                .put("evenements_perdus", m.stats?.optLong("evenements_perdus") ?: 0)
                .put("lecture", "batterie : consommation du téléphone entier (écran, Wi-Fi, voix), pas celle du diagnostic seul")
            BlackBoxPack.put(zip, "app/performance.json", perf.toString(2).toByteArray(), files, Nature.MESURE, "performances et état du téléphone pendant la capture")
            m.stats?.optJSONObject("trace")?.let { st ->
                if (st.optLong("dropped") > 0) missing += "${st.optLong("dropped")} paquet(s) reçus mais perdus par l'enregistrement (disque trop lent)"
            }

            extras.forEach { (name, text) ->
                val safe = name.filter { it.isLetterOrDigit() || it in "._-" }.ifEmpty { "extra.txt" }
                BlackBoxPack.put(zip, "app/$safe", RdCapture.mask(text).toByteArray(), files, Nature.MESURE, "diagnostic de l'application : $safe")
            }

            // G. Sessions de course du journal : fichiers de la boîte noire, sans seconde copie de la trace.
            courses.forEachIndexed { i, c ->
                val folder = "sessions/%02d_%s/".format(i + 1, c.sessionId.filter { it.isLetterOrDigit() || it == '-' })
                val s = BlackBoxPack.writeCourse(zip, folder, c, device, files, zone)
                sessionsJson.put(s.json.put("folder", folder))
            }
            if (courses.isEmpty()) item("événements de course, stratégie, Véga", false,
                "aucune session de course ouverte pendant la capture (menus, contre-la-montre sans tour bouclé…)") else item("événements de course, stratégie, Véga", true)

            val readme = readme(m, files, missing, completeness, frames, courses.size, nowMs, zone)
            BlackBoxPack.put(zip, "README.md", readme.toByteArray(), files, Nature.CALCUL, "résumé lisible, données manquantes, mode d'emploi")
            val manifest = JSONObject()
                .put("format", FORMAT).put("formatVersion", FORMAT_VERSION).put("kind", "diagnostic-rd")
                .put("createdAt", Instant.ofEpochMilli(nowMs).toString())
                .put("generator", JSONObject().put("application", "GT7 Pitwall").put("version", device.appVersion).put("build", device.appBuild))
                .put("capture", m.id).put("traceFrames", frames)
                .put("sessions", sessionsJson)
                .put("files", files)
                .put("completeness", completeness)
                .put("missing", JSONArray(missing))
                .put("natures", JSONObject(Nature.entries.associate { it.name to it.label }))
                .put("integrity", "SHA-256 et taille de chaque fichier ci-dessus ; manifest.json exclu ; traceFrames = échantillons relus dans raw/telemetry.gt7trace")
                .put("privacy", "local, partagé volontairement ; aucune adresse réseau (masquée), aucun jeton, aucune clé, aucun son")
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString(2).toByteArray())
            zip.closeEntry()
        }
        val v = verify(tmp)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) { tmp.copyTo(target, overwrite = true); tmp.delete() }
        return Result(target, target.length(), missing, v)
    }

    // ------------------------------------------------------------------------------------------------ sondes hors course

    /**
     * Recensement des champs d'une trace (octets toujours nuls par taille, rapport conseillé, voitures 0x124, 8e rapport) :
     * même calcul que `decoded/field_census.json`, pour comparer une ancienne trace à une capture R&D (Lab `rd-compare`).
     */
    fun census(trace: File): JSONObject = runProbes(trace, 0L, ZoneId.systemDefault()).census

    private class Probes(val census: JSONObject, val position: String, val gap: String)

    private fun runProbes(trace: File, startWallMs: Long, zone: ZoneId): Probes {
        val position = PositionProbe(maxEvents = 2_000)
        val gap = GapHunter(maxLines = 3_000).apply { setEnabled(true) }
        val nonZero = HashMap<Int, IntArray>()
        val countBySize = HashMap<Int, Int>()
        val suggested = sortedMapOf<Int, Int>()
        val gearPairs = sortedMapOf<String, Int>()
        val cars = sortedMapOf<Int, Int>()
        val ratio8 = sortedMapOf<String, Int>()
        trace.inputStream().use { input ->
            TelemetryTrace.stream(input) { f ->
                val now = startWallMs + f.atMs
                val b = f.plain
                val nz = nonZero.getOrPut(b.size) { IntArray(b.size) }
                countBySize[b.size] = (countBySize[b.size] ?: 0) + 1
                for (k in b.indices) if (b[k].toInt() != 0) nz[k]++
                gap.onFrame(b, b.size, now)
                TelemetryParser.parseDecrypted(b)?.let { p ->
                    position.onPacket(p, now)
                    val g = b[0x90].toInt() and 0xFF
                    if (p.carCode > 0) {
                        suggested.merge(g ushr 4, 1, Int::plus) // en piste seulement : les menus (voiture 0) fausseraient la répartition
                        cars.merge(p.carCode, 1, Int::plus)
                        gearPairs.merge("${g and 15}/${g ushr 4}", 1, Int::plus)
                        val r8 = ByteBuffer.wrap(b, 0x120, 4).order(ByteOrder.LITTLE_ENDIAN).float
                        if (ratio8.size < 50 || "%.3f".format(java.util.Locale.ROOT, r8) in ratio8) ratio8.merge("%.3f".format(java.util.Locale.ROOT, r8), 1, Int::plus)
                    }
                }
                true
            }
        }
        val bySize = JSONObject()
        for ((size, nz) in nonZero.toSortedMap()) {
            val n = countBySize[size] ?: 0
            val zero = mutableListOf<String>()
            var s = -1
            for (k in 0..nz.size) {
                val isZero = k < nz.size && nz[k] == 0
                if (isZero && s < 0) s = k
                if (!isZero && s >= 0) { zero += if (k - 1 == s) "0x%X".format(s) else "0x%X-0x%X".format(s, k - 1); s = -1 }
            }
            bySize.put("$size", JSONObject().put("paquets", n).put("octets_toujours_nuls", JSONArray(zero))
                .put("part_non_nulle_par_octet", JSONArray(nz.map { if (n == 0) 0.0 else Math.round(it * 1000.0 / n) / 1000.0 })))
        }
        val census = JSONObject()
            .put("par_taille", bySize)
            .put("rapport_conseille_quartet_haut_0x90", JSONObject(suggested.mapKeys { "${it.key}" }))
            .put("rapport_engage_sur_conseille_en_piste", JSONObject(gearPairs))
            .put("voitures_0x124", JSONObject(cars.mapKeys { "${it.key}" }))
            .put("rapport_8_0x120_valeurs", JSONObject(ratio8))
            .put("lecture", "MESURE brute. « toujours nul » sur cette capture seulement ; une zone non nulle n'a AUCUNE signification attribuée tant qu'elle n'est pas prouvée. 15 dans le quartet haut = aucun rapport conseillé.")
        return Probes(census, position.export(zone), gap.export())
    }

    // ------------------------------------------------------------------------------------------------ lecture des fichiers de capture

    class Unknown(val tMs: Int, val size: Int, val bytes: ByteArray)

    fun readUnknown(f: File): List<Unknown> {
        if (!f.isFile) return emptyList()
        val out = mutableListOf<Unknown>()
        DataInputStream(f.inputStream().buffered()).use { d ->
            try {
                while (true) {
                    val t = d.readInt(); val size = d.readUnsignedShort(); val n = d.readUnsignedShort()
                    if (n > RdCapture.MAX_SAMPLE_BYTES) break
                    val b = ByteArray(n); d.readFully(b)
                    out += Unknown(t, size, b)
                }
            } catch (_: EOFException) {}
        }
        return out
    }

    private fun readEvents(f: File): List<JSONObject> =
        if (!f.isFile) emptyList() else f.readLines().filter { it.isNotBlank() }.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }

    // ------------------------------------------------------------------------------------------------ README

    private fun readme(m: RdCapture.Meta, files: JSONArray, missing: List<String>, completeness: JSONArray, frames: Int, sessions: Int, nowMs: Long, zone: ZoneId): String = buildString {
        val fmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").withZone(zone)
        appendLine("# GT7 Pitwall — Diagnostic R&D ${m.id}")
        appendLine()
        appendLine("- Mode déclaré : **${m.context.mode.label}** ; version de GT7 déclarée : **${m.context.gt7Version.ifEmpty { "non renseignée" }}**")
        appendLine("- Pitwall ${m.context.pitwallVersion} (build ${m.context.pitwallBuild})")
        appendLine("- Début ${fmt.format(Instant.ofEpochMilli(m.startedAtMs))}, durée ${m.durationMs / 60_000} min ${(m.durationMs / 1000) % 60} s, état ${m.state.name}")
        m.stats?.let { s ->
            appendLine("- Datagrammes reçus : ${s.optLong("datagrammes")} ; illisibles : ${s.optLong("illisibles")} ; tailles : ${s.optJSONObject("tailles")}")
        }
        appendLine("- Échantillons dans la trace : $frames ; sessions de course : $sessions")
        if (m.context.note.isNotBlank()) appendLine("- Note du pilote : ${RdCapture.mask(m.context.note)}")
        appendLine()
        appendLine("## Complétude")
        for (i in 0 until completeness.length()) {
            val c = completeness.getJSONObject(i)
            appendLine("- ${if (c.optBoolean("present")) "présent" else "absent"} — ${c.optString("element")}" + (if (c.isNull("raison")) "" else " (${c.optString("raison")})"))
        }
        if (missing.isNotEmpty()) {
            appendLine()
            appendLine("## Données manquantes ou partielles")
            missing.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("## Natures")
        appendLine("MESURE = lu dans les paquets GT7 ; CALCUL = produit par Pitwall ; ESTIMATION = valeur approchée ; DECLARATION = saisi par le pilote ;")
        appendLine("SIMULATION = recalculé hors course. Une zone d'octets inconnue n'a aucune signification attribuée sans preuve.")
        appendLine()
        appendLine("## Fichiers")
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            appendLine("- `${f.getString("path")}` (${f.getLong("bytes")} octets, ${f.getString("nature")}) : ${f.getString("description")}")
        }
        appendLine()
        appendLine("## Exploitation")
        appendLine("- Rejouer : `lab replay raw/telemetry.gt7trace` (Pitwall Lab).")
        appendLine("- Comparer deux versions de GT7 : `decoded/field_census.json` de chaque capture (octets toujours nuls, rapport conseillé, 0x124).")
        appendLine("- Intégrité : `manifest.json` (SHA-256 de chaque fichier). Généré le ${fmt.format(Instant.ofEpochMilli(nowMs))}.")
    }

    // ------------------------------------------------------------------------------------------------ vérification

    /** Rouvre le ZIP : manifeste, fichiers obligatoires, taille et SHA-256, JSON lisibles, trace relue en entier, aucun secret visible. */
    fun verify(zipFile: File): BlackBoxPack.Verification {
        val problems = mutableListOf<String>()
        val frames = mutableMapOf<String, Int>()
        var count = 0
        runCatching {
            ZipFile(zipFile).use { z ->
                val man = JSONObject(z.getInputStream(z.getEntry("manifest.json") ?: error("manifest.json absent")).readBytes().toString(Charsets.UTF_8))
                if (man.optString("format") != FORMAT) problems += "format inattendu : ${man.optString("format")}"
                val list = man.getJSONArray("files")
                val paths = (0 until list.length()).map { list.getJSONObject(it).getString("path") }.toSet()
                REQUIRED.filterNot { it in paths }.forEach { problems += "fichier obligatoire absent : $it" }
                for (i in 0 until list.length()) {
                    val f = list.getJSONObject(i)
                    val path = f.getString("path")
                    val entry = z.getEntry(path)
                    if (entry == null) { problems += "fichier absent : $path"; continue }
                    count++
                    val md = MessageDigest.getInstance("SHA-256")
                    var n = 0L
                    z.getInputStream(entry).use { ins -> val buf = ByteArray(64 * 1024); while (true) { val k = ins.read(buf); if (k < 0) break; md.update(buf, 0, k); n += k } }
                    if (n != f.getLong("bytes")) problems += "taille incorrecte : $path"
                    if (BlackBoxPack.hex(md.digest()) != f.getString("sha256")) problems += "empreinte SHA-256 incorrecte : $path"
                    when {
                        path.endsWith(".gt7trace") -> frames[path] = z.getInputStream(entry).use { TelemetryTrace.stream(it) { true } }
                        path.endsWith(".json") -> if (runCatching { JSONObject(z.getInputStream(entry).readBytes().toString(Charsets.UTF_8)) }.isFailure) problems += "JSON illisible : $path"
                        path.endsWith(".jsonl") -> z.getInputStream(entry).bufferedReader().useLines { lines ->
                            if (lines.filter { it.isNotBlank() }.any { runCatching { JSONObject(it) }.isFailure }) problems += "ligne JSON illisible : $path"
                        }
                    }
                    if (!path.endsWith(".gt7trace") && !path.endsWith(".bin") && path != "decoded/field_census.json" && entry.size < 20_000_000) {
                        val text = z.getInputStream(entry).readBytes().toString(Charsets.UTF_8)
                        if (BlackBoxPack.IPV4.containsMatchIn(text)) problems += "adresse IP visible : $path"
                        if (BlackBoxPack.SECRET.containsMatchIn(text)) problems += "secret possible : $path"
                    }
                }
                val expected = man.optInt("traceFrames")
                frames["raw/telemetry.gt7trace"]?.let { if (it != expected) problems += "trace : $it échantillons relus, $expected attendus" }
            }
        }.onFailure { problems += "ZIP illisible : ${it.message ?: it.javaClass.simpleName}" }
        return BlackBoxPack.Verification(problems.isEmpty(), problems, count, frames)
    }
}
