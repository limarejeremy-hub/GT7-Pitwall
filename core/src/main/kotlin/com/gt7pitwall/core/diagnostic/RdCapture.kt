package com.gt7pitwall.core.diagnostic

import com.gt7pitwall.core.blackbox.BlackBox
import com.gt7pitwall.core.blackbox.BlackBoxPack
import com.gt7pitwall.core.telemetry.TelemetryRecorder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Diagnostic R&D : l'outil permanent de recherche de Pitwall. Un clic pour démarrer, un clic pour terminer et obtenir un
 * seul ZIP ([RdPack]). Pendant la capture, AUCUNE autre action : tout ce qui sert à la recherche est pris automatiquement.
 *
 * Pris pendant la capture (fil de réception UDP : seulement des compteurs et une file bornée, jamais d'écriture disque) :
 * - chaque paquet déchiffré, sans décimation ([TelemetryRecorder.ALL_PACKETS], fil d'écriture gzip séparé) ;
 * - chaque datagramme compté par taille, déchiffrable ou non ; les changements de taille (= de format) horodatés ;
 * - des échantillons CHIFFRÉS des datagrammes que Pitwall ne sait pas déchiffrer (nouveau format, nouvelle clé) :
 *   au plus [MAX_UNKNOWN_PER_SIZE] par taille et [MAX_UNKNOWN] au total, seule façon d'étudier un format inconnu ;
 * - les états de connexion et de format (heartbeat envoyé, format reçu) et les événements de l'application
 *   (erreurs, anomalies, mesures de batterie, mémoire) ;
 * - le temps de calcul du moteur par paquet (histogramme), pour mesurer l'effet du diagnostic lui-même.
 *
 * Calculé seulement au moment du ZIP, hors course : télémétrie lisible, diagnostic position, Gap Hunter, événements
 * mesurés (stands, carburant, pneus), à partir de la trace. Rien de cela ne coûte pendant la conduite.
 *
 * Ne modifie ni la négociation UDP ni le décodage : la capture se branche sur les mêmes points d'observation que la
 * trace manuelle et la boîte noire.
 *
 * Fermeture brutale : la trace est vidée toutes les 2 s (gzip « sync flush »), les événements sont ajoutés au fil de
 * l'eau ; au lancement suivant la capture passe « RECOVERED » et reste exportable.
 */
class RdCapture(
    val root: File,
    private val clock: () -> Long = System::currentTimeMillis,
    val limits: Limits = Limits(),
) {
    data class Limits(
        /** Au-delà, la trace s'arrête (événement d'anomalie), la capture continue pour le reste. */
        val maxTraceBytes: Long = 1536L * 1_048_576,
        val maxDurationMs: Long = 12L * 3_600_000,
        /** Captures gardées sur le téléphone (les plus anciennes partent, jamais celle en cours). */
        val keep: Int = 5,
        val maxEvents: Int = 20_000,
    )

    /** Mode de jeu DÉCLARÉ par le pilote au démarrage (GT7 ne le transmet pas). */
    enum class Mode(val label: String) {
        TIME_TRIAL("Contre-la-montre"),
        OFFLINE_RACE("Course hors ligne"),
        SPORT_A("Course Sport A"),
        SPORT_B("Course Sport B"),
        SPORT_C("Course Sport C"),
        LOBBY("Salon en ligne"),
        OTHER("Autre (menus, essais libres, garage)"),
    }

    /** Contexte saisi au démarrage. Tout est DÉCLARATION, jamais une mesure. */
    data class Context(
        val gt7Version: String,
        val mode: Mode,
        val note: String = "",
        val pitwallVersion: String = "inconnue",
        val pitwallBuild: String = "inconnu",
    )

    enum class State { RECORDING, FINISHED, RECOVERED }

    data class Meta(
        val id: String,
        val state: State,
        val startedAtMs: Long,
        val endedAtMs: Long?,
        val context: Context,
        val stopReason: String?,
        val stats: JSONObject?,
        val dir: File,
    ) {
        val trace: File get() = File(dir, TRACE)
        val bytes: Long get() = dir.listFiles().orEmpty().sumOf { it.length() }
        val durationMs: Long get() = ((endedAtMs ?: System.currentTimeMillis()) - startedAtMs).coerceAtLeast(0)
    }

    /** Résumé affiché pendant la capture (lu par l'écran une fois par seconde au plus). */
    data class Live(val running: Boolean, val id: String?, val durationMs: Long, val packets: Long, val unknown: Long, val sizes: Map<Int, Long>, val traceBytes: Long, val dropped: Long, val events: Int)

    private val recorder = TelemetryRecorder(clock = clock, maxBytes = limits.maxTraceBytes, maxDurationMs = limits.maxDurationMs)

    // Écritures secondaires (événements, échantillons) : un fil unique, file bornée ; jamais sur le fil de réception.
    private val io = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(IO_QUEUE)) { r -> Thread(r, "rd-capture").apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true); rejectedExecutionHandler = ThreadPoolExecutor.DiscardPolicy() }
    private val ioPending = AtomicInteger()
    @Volatile private var ioLost = 0L

    @Volatile var current: Meta? = null; private set

    // Compteurs (fil de réception) : protégés par [lock], opérations de quelques nanosecondes.
    private val lock = Any()
    private val sizes = HashMap<Int, Long>()
    private val unknownBySize = HashMap<Int, Long>()
    private val unknownKept = HashMap<Int, Int>()
    private var unknownTotalKept = 0
    private var packets = 0L
    private var unknown = 0L
    private var lastSize = -1
    private var transitions = 0
    private var events = 0
    private var lastStatus: String? = null
    private val procHist = LongArray(PROC_BUCKETS_US.size + 1)
    private var procMaxUs = 0L
    private var procCount = 0L

    init {
        root.mkdirs()
        // Reprise : une capture restée « RECORDING » (fermeture brutale) devient « RECOVERED », exportable.
        captures().filter { it.state == State.RECORDING }.forEach { m ->
            writeMeta(m.copy(state = State.RECOVERED, endedAtMs = lastWrite(m.dir), stopReason = "fermeture brutale de Pitwall : capture récupérée"))
        }
    }

    val running: Boolean get() = current?.state == State.RECORDING

    /** Démarre une capture. Une capture déjà en cours est d'abord terminée. Renvoie son identifiant. */
    @Synchronized
    fun start(context: Context): String {
        if (running) stop("nouvelle capture démarrée")
        val now = clock()
        val id = "rd-" + java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(now))
        val dir = File(root, id).apply { mkdirs() }
        synchronized(lock) {
            sizes.clear(); unknownBySize.clear(); unknownKept.clear(); unknownTotalKept = 0
            packets = 0; unknown = 0; lastSize = -1; transitions = 0; events = 0; lastStatus = null
            procHist.fill(0); procMaxUs = 0; procCount = 0
        }
        ioLost = 0
        val ctx = context.copy(gt7Version = cleanVersion(context.gt7Version), note = context.note.take(500))
        val m = Meta(id, State.RECORDING, now, null, ctx, null, null, dir)
        writeMeta(m)
        current = m
        recorder.start(File(dir, TRACE).outputStream().buffered(64 * 1024), TelemetryRecorder.ALL_PACKETS)
        event("CAPTURE", "Diagnostic R&D démarré : ${ctx.mode.label}, GT7 ${ctx.gt7Version.ifEmpty { "non renseignée" }}", now)
        return id
    }

    /**
     * Fil de réception : chaque datagramme. [plain] déchiffré (null : Pitwall ne sait pas le lire) ; [encrypted] les
     * octets reçus (lus seulement pour un datagramme illisible, et copiés seulement s'il reste de la place).
     */
    fun onDatagram(plain: ByteArray?, size: Int, encrypted: ByteArray?, nowMs: Long) {
        if (!running) return
        var keep = false
        var changed: Int? = null
        synchronized(lock) {
            packets++
            sizes[size] = (sizes[size] ?: 0) + 1
            if (size != lastSize) { if (lastSize >= 0) { changed = lastSize; transitions++ }; lastSize = size }
            if (plain == null) {
                unknown++
                unknownBySize[size] = (unknownBySize[size] ?: 0) + 1
                val k = unknownKept[size] ?: 0
                if (encrypted != null && k < MAX_UNKNOWN_PER_SIZE && unknownTotalKept < MAX_UNKNOWN) {
                    unknownKept[size] = k + 1; unknownTotalKept++; keep = true
                }
            }
        }
        if (plain != null) recorder.onFrame(plain, nowMs)
        changed?.let { from -> event("FORMAT", "taille des paquets : $from → $size octets", nowMs, mapOf("de" to "$from", "vers" to "$size")) }
        if (keep && encrypted != null) {
            val copy = encrypted.copyOf(minOf(size, encrypted.size, MAX_SAMPLE_BYTES))
            val dir = current?.dir ?: return
            val t = nowMs - (current?.startedAtMs ?: nowMs)
            submit {
                java.io.DataOutputStream(java.io.FileOutputStream(File(dir, UNKNOWN_BIN), true).buffered()).use { o ->
                    o.writeInt(t.toInt()); o.writeShort(size); o.writeShort(copy.size); o.write(copy)
                }
            }
        }
    }

    /** État de connexion ou de format (heartbeat envoyé, format reçu, silence) : noté seulement s'il change. */
    fun onStatus(text: String, nowMs: Long) {
        if (!running) return
        val changed = synchronized(lock) { (text != lastStatus).also { lastStatus = text } }
        if (changed) event("CONNEXION", text, nowMs)
    }

    /**
     * Fin d'une sonde des formats pendant la capture : un événement SONDE de synthèse, puis un par octet de heartbeat
     * essayé (paquets, tailles, clés connues qui les déchiffrent). Repris dans `formats/formats.json`.
     */
    fun onFormatScan(scan: com.gt7pitwall.core.telemetry.TelemetryClient.FormatScan, nowMs: Long = clock()) {
        if (!running) return
        val how = if (scan.stopIfOnTrack) "automatique (menus)" else "manuelle"
        val end = when {
            scan.stoppedOnTrack -> "arrêtée : voiture en piste"
            scan.results.size < scan.total -> "arrêtée avant la fin"
            else -> "complète"
        }
        val answered = scan.results.filter { it.packets > 0 }.joinToString(", ") { r -> "${r.heartbeat} → ${r.sizes.keys.joinToString("/")} octets" }
        event(SCAN_EVENT, "sonde des formats $how, $end : ${scan.results.size}/${scan.total} octets essayés ; réponses : ${answered.ifEmpty { "aucune" }}", nowMs,
            mapOf("lancement" to how, "fin" to end, "essayes" to "${scan.results.size}", "prevus" to "${scan.total}"))
        scan.results.forEach { r ->
            event(SCAN_EVENT, "heartbeat '${r.heartbeat}' : ${r.packets} paquet(s)", nowMs, mapOf(
                "heartbeat" to "${r.heartbeat}",
                "paquets" to "${r.packets}",
                "tailles" to r.sizes.entries.joinToString(" ") { "${it.key}:${it.value}" },
                "cles_connues" to r.keys.joinToString(" ") { it.name },
                "flux_precedent_encore_actif" to "${r.previousStreamStillOn}",
            ))
        }
    }

    /** Temps de calcul du moteur pour un paquet (fil du moteur). */
    fun onProcessing(ns: Long) {
        if (!running) return
        val us = ns / 1_000
        synchronized(lock) {
            val i = PROC_BUCKETS_US.indexOfFirst { us <= it }.let { if (it < 0) PROC_BUCKETS_US.size else it }
            procHist[i]++; procCount++; if (us > procMaxUs) procMaxUs = us
        }
    }

    /**
     * Événement de l'application (ERREUR, ANOMALIE, PERF, BATTERIE, MEMOIRE, NOTE…). Ajouté au fichier de la capture
     * sur le fil d'écriture ; borné à [Limits.maxEvents].
     */
    fun event(kind: String, text: String, nowMs: Long = clock(), details: Map<String, String> = emptyMap()) {
        val m = current ?: return
        if (m.state != State.RECORDING) return
        val n = synchronized(lock) { ++events }
        if (n > limits.maxEvents) return
        val line = JSONObject().put("t_ms", nowMs - m.startedAtMs).put("heure", java.time.Instant.ofEpochMilli(nowMs).toString())
            .put("type", kind).put("texte", mask(text))
        if (details.isNotEmpty()) line.put("details", JSONObject(details.mapValues { mask(it.value) }))
        if (n == limits.maxEvents) line.put("texte", "limite de ${limits.maxEvents} événements atteinte : les suivants ne sont pas gardés")
        val dir = m.dir
        val s = line.toString()
        submit { File(dir, EVENTS).appendText(s + "\n") }
    }

    /**
     * Plantage de l'application : écrit SUR-LE-CHAMP (le processus va s'arrêter), sans passer par le fil d'écriture.
     * La capture sera reprise « RECOVERED » au lancement suivant, avec cette ligne.
     */
    fun crash(t: Throwable) {
        val m = current ?: return
        if (m.state != State.RECORDING) return
        runCatching {
            val line = JSONObject().put("t_ms", clock() - m.startedAtMs).put("heure", java.time.Instant.ofEpochMilli(clock()).toString())
                .put("type", "PLANTAGE").put("texte", mask("${t.javaClass.name}: ${t.message}"))
                .put("details", JSONObject().put("pile", mask(t.stackTrace.take(25).joinToString("\n") { "  at $it" })))
            File(m.dir, EVENTS).appendText(line.toString() + "\n")
        }
    }

    fun live(): Live {
        val m = current
        val st = recorder.stats()
        return synchronized(lock) {
            Live(running, m?.id, if (running && m != null) clock() - m.startedAtMs else 0, packets, unknown, sizes.toMap(), st.writtenBytes, st.dropped, events)
        }
    }

    /** Termine la capture : trace finalisée, statistiques et échantillons écrits. Renvoie la capture terminée. */
    @Synchronized
    fun stop(reason: String = "terminé par le pilote"): Meta? {
        val m = current ?: return null
        if (m.state != State.RECORDING) return m
        val now = clock()
        event("CAPTURE", "Diagnostic R&D terminé : $reason", now)
        recorder.stop(reason)
        // Attendre le fil d'écriture secondaire (événements, échantillons) avant d'écrire les statistiques.
        val done = java.util.concurrent.CountDownLatch(1)
        io.execute { done.countDown() }
        done.await(5, TimeUnit.SECONDS)
        val st = recorder.stats()
        val stats = synchronized(lock) {
            JSONObject()
                .put("datagrammes", packets).put("illisibles", unknown)
                .put("tailles", JSONObject(sizes.toSortedMap().mapKeys { "${it.key}" }))
                .put("illisibles_par_taille", JSONObject(unknownBySize.toSortedMap().mapKeys { "${it.key}" }))
                .put("echantillons_chiffres_gardes", unknownTotalKept)
                .put("changements_de_taille", transitions)
                .put("evenements", events.coerceAtMost(limits.maxEvents)).put("evenements_perdus", ioLost)
                .put("trace", BlackBox.statsJson(st))
                .put("calcul_moteur_us", JSONObject()
                    .put("paquets", procCount).put("max", procMaxUs)
                    .put("seuils_us", JSONArray(PROC_BUCKETS_US.toList() + listOf("plus")))
                    .put("histogramme", JSONArray(procHist.toList())))
        }
        val traceStopped = st.stopReason?.takeIf { it != reason && it != "relancé" }
        val done2 = m.copy(state = State.FINISHED, endedAtMs = now, stopReason = reason + (traceStopped?.let { " (trace arrêtée avant : $it)" } ?: ""), stats = stats)
        writeMeta(done2)
        current = done2
        prune(keep = done2.id)
        return done2
    }

    fun captures(): List<Meta> = root.listFiles { f -> f.isDirectory }.orEmpty().mapNotNull(::readMeta).sortedByDescending { it.startedAtMs }

    fun meta(id: String): Meta? = readMeta(File(root, id.filter { it.isLetterOrDigit() || it == '-' }))

    /** Supprime une capture (jamais celle en cours). */
    fun delete(id: String): Boolean {
        if (running && current?.id == id) return false
        return meta(id)?.dir?.deleteRecursively() == true
    }

    private fun prune(keep: String) {
        captures().filter { it.id != keep && it.state != State.RECORDING }.drop((limits.keep - 1).coerceAtLeast(0)).forEach { it.dir.deleteRecursively() }
    }

    private fun submit(task: () -> Unit) {
        if (ioPending.get() >= IO_QUEUE) { ioLost++; return }
        ioPending.incrementAndGet()
        io.execute { try { runCatching(task) } finally { ioPending.decrementAndGet() } }
    }

    private fun lastWrite(dir: File): Long = dir.listFiles().orEmpty().maxOfOrNull { it.lastModified() } ?: dir.lastModified()

    private fun writeMeta(m: Meta) {
        val o = JSONObject().put("format", 1).put("id", m.id).put("state", m.state.name).put("startedAtMs", m.startedAtMs)
            .put("endedAtMs", m.endedAtMs ?: JSONObject.NULL).put("stopReason", m.stopReason ?: JSONObject.NULL)
            .put("context", JSONObject().put("gt7Version", m.context.gt7Version).put("mode", m.context.mode.name).put("note", m.context.note)
                .put("pitwallVersion", m.context.pitwallVersion).put("pitwallBuild", m.context.pitwallBuild))
            .put("stats", m.stats ?: JSONObject.NULL)
        val tmp = File(m.dir, "$META.tmp")
        tmp.writeText(o.toString(2))
        if (!tmp.renameTo(File(m.dir, META))) { File(m.dir, META).writeText(o.toString(2)); tmp.delete() }
    }

    private fun readMeta(dir: File): Meta? = runCatching {
        val o = JSONObject(File(dir, META).readText())
        val c = o.getJSONObject("context")
        Meta(
            o.getString("id"), State.valueOf(o.getString("state")), o.getLong("startedAtMs"),
            if (o.isNull("endedAtMs")) null else o.getLong("endedAtMs"),
            Context(c.optString("gt7Version"), runCatching { Mode.valueOf(c.optString("mode")) }.getOrDefault(Mode.OTHER), c.optString("note"),
                c.optString("pitwallVersion", "inconnue"), c.optString("pitwallBuild", "inconnu")),
            if (o.isNull("stopReason")) null else o.getString("stopReason"),
            o.optJSONObject("stats"), dir,
        )
    }.getOrNull()

    companion object {
        const val META = "meta.json"
        const val TRACE = "telemetry.gt7trace"
        const val EVENTS = "events.jsonl"
        const val UNKNOWN_BIN = "unknown_encrypted.bin"
        const val MAX_UNKNOWN_PER_SIZE = 16
        const val MAX_UNKNOWN = 256
        const val MAX_SAMPLE_BYTES = 2_048
        const val IO_QUEUE = 2_000
        val PROC_BUCKETS_US = longArrayOf(100, 250, 500, 1_000, 2_000, 4_000, 8_000, 16_000)

        /** Version de GT7 saisie : chiffres et points seulement, trois nombres au plus (« 1.73 », « 1.73.1 »). */
        fun cleanVersion(v: String): String = v.trim().filter { it.isDigit() || it == '.' }.split('.').filter { it.isNotEmpty() }.take(3).joinToString(".").take(12)

        /**
         * État de connexion réduit à ce qui sert la recherche (format reçu, heartbeat demandé, replis), sans adresse ni
         * débit instantané : une ligne n'est écrite que lorsqu'il change vraiment.
         */
        const val SCAN_EVENT = "SONDE"

        /**
         * Sonde des formats automatique au démarrage du diagnostic : renvoie null pour la lancer, sinon la raison de ne
         * pas la lancer. Elle coupe la télémétrie quelques minutes : seulement si GT7 envoie des paquets ([lastPacketAgeMs]
         * récent) et que le dernier dit « voiture hors piste » (menus, chargement).
         */
        fun autoScanRefusal(lastPacketAgeMs: Long?, onTrack: Boolean, scanBusy: Boolean): String? = when {
            scanBusy -> "une sonde est déjà en cours"
            lastPacketAgeMs == null || lastPacketAgeMs > AUTO_SCAN_MAX_PACKET_AGE_MS -> "aucune télémétrie reçue : connecte Pitwall à la PS5, ou lance la sonde à la main dans le Garage"
            onTrack -> "voiture en piste : la sonde coupe la télémétrie, elle ne part que dans les menus de GT7"
            else -> null
        }

        const val AUTO_SCAN_MAX_PACKET_AGE_MS = 3_000L

        fun statusLabel(s: com.gt7pitwall.core.telemetry.ConnectionStatus): String = when (s) {
            is com.gt7pitwall.core.telemetry.ConnectionStatus.Stopped -> "télémétrie arrêtée"
            is com.gt7pitwall.core.telemetry.ConnectionStatus.Searching -> "recherche de la PS5 (heartbeats envoyés)"
            is com.gt7pitwall.core.telemetry.ConnectionStatus.Receiving -> "réception : format reçu ${s.format.label} (${s.format.size} octets), heartbeat demandé « ${s.requested.label} »" +
                (if (s.unanswered.isNotEmpty()) ", sans réponse lisible : ${s.unanswered.joinToString { it.label }}" else "") +
                (if (s.invalidPackets > 0) ", datagrammes illisibles présents (dernier : ${s.lastInvalidSize} octets)" else "")
            is com.gt7pitwall.core.telemetry.ConnectionStatus.NoData -> "plus aucun paquet (silence)"
            is com.gt7pitwall.core.telemetry.ConnectionStatus.Error -> "erreur de connexion : ${mask(s.message)}"
        }

        /** Masque toute adresse IPv4 et toute forme de secret dans un texte (états de connexion, erreurs). */
        fun mask(s: String): String = BlackBoxPack.SECRET.replace(BlackBoxPack.IPV4.replace(s, "<adresse masquée>"), "<secret masqué>")
    }
}
