package com.gt7pitwall.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gt7pitwall.app.engine.PitwallEngine
import com.gt7pitwall.app.ui.theme.PitColors
import com.gt7pitwall.core.diagnostic.RdCapture
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Diagnostic R&D : un clic pour démarrer, un clic pour terminer et partager un seul ZIP. Rien d'autre à faire pendant la
 * course. La version de GT7 et le mode sont DÉCLARÉS par le pilote (GT7 ne les transmet pas).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RdDiagnosticCard(engine: PitwallEngine) {
    val rd = engine.rdCapture ?: return
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("rd_diagnostic", android.content.Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(rd.running) }
    var version by remember { mutableStateOf(prefs.getString("gt7", "1.73") ?: "1.73") }
    var mode by remember { mutableStateOf(runCatching { RdCapture.Mode.valueOf(prefs.getString("mode", null) ?: "") }.getOrDefault(RdCapture.Mode.TIME_TRIAL)) }
    var note by remember { mutableStateOf("") }
    var live by remember { mutableStateOf(rd.live()) }
    var status by remember { mutableStateOf<PitwallEngine.ShareStatus?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scan by engine.formatScan.collectAsState()
    val recovered = remember(running, status) { rd.captures().firstOrNull { it.state == RdCapture.State.RECOVERED } }

    LaunchedEffect(running) {
        while (running) {
            live = rd.live()
            running = rd.running
            delay(1_000)
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Diagnostic R&D", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            if (!running) {
                Text(
                    "Un clic pour démarrer, un clic pour terminer : un seul fichier ZIP à partager (paquets bruts, formats, " +
                        "course, stratégie, Véga, erreurs, performances). Rien d'autre à lancer pendant la course.",
                    style = MaterialTheme.typography.bodySmall, color = PitColors.Muted,
                )
                Text(
                    "Démarré dans un menu de GT7, le diagnostic sonde d'abord les formats de la PS5 (environ 5 min, " +
                        "télémétrie coupée). La sonde s'arrête dès que tu es en piste.",
                    style = MaterialTheme.typography.bodySmall, color = PitColors.Muted,
                )
                OutlinedTextField(
                    value = version, onValueChange = { version = it.take(12) }, singleLine = true,
                    label = { Text("Version de GT7 (écran titre de la PS5)") }, modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RdCapture.Mode.entries.forEach { m -> FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) }) }
                }
                OutlinedTextField(
                    value = note, onValueChange = { note = it.take(200) }, singleLine = true,
                    label = { Text("Note (facultatif) : circuit, voiture, essai") }, modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        prefs.edit().putString("gt7", version).putString("mode", mode.name).apply()
                        engine.startRd(version, mode, note)
                        status = null
                        running = true
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("Démarrer le diagnostic", fontWeight = FontWeight.Bold) }
                recovered?.let { r ->
                    TextButton(onClick = {
                        busy = true
                        status = PitwallEngine.ShareStatus("Préparation du fichier…")
                        scope.launch {
                            val s = engine.exportRd(r.id)
                            status = s; busy = false
                            s.file?.takeIf { s.ok }?.let { shareZip(context, it) }
                        }
                    }, enabled = !busy) { Text("Exporter la capture interrompue du ${java.text.SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE).format(java.util.Date(r.startedAtMs))}") }
                }
            } else {
                val mo = live.traceBytes / 1_048_576.0
                Text(
                    "● Enregistrement : ${live.durationMs / 60_000} min ${(live.durationMs / 1000) % 60} s — ${live.packets} paquets, " +
                        "tailles ${live.sizes.keys.sorted().joinToString("/")} octets, ${"%.1f".format(Locale.FRANCE, mo)} Mo",
                    color = PitColors.Red, fontWeight = FontWeight.Bold,
                )
                if (scan.running) Text(
                    "Sonde des formats : ${scan.done}/${scan.total}" + (scan.current?.let { " (« $it »)" } ?: "") +
                        " — télémétrie coupée, entrer en piste l'arrête en moins d'une minute.",
                    color = PitColors.Yellow, style = MaterialTheme.typography.bodySmall,
                )
                if (live.unknown > 0) Text("${live.unknown} paquet(s) illisible(s) : échantillons gardés pour analyse.", color = PitColors.Yellow, style = MaterialTheme.typography.bodySmall)
                if (live.dropped > 0) Text("${live.dropped} paquet(s) perdus par l'enregistrement (stockage lent).", color = PitColors.Yellow, style = MaterialTheme.typography.bodySmall)
                Button(
                    onClick = {
                        busy = true
                        running = false
                        status = PitwallEngine.ShareStatus("Fin de capture et préparation du fichier…")
                        scope.launch {
                            val s = engine.exportRd()
                            status = s; busy = false
                            s.file?.takeIf { s.ok }?.let { shareZip(context, it) }
                        }
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = PitColors.Red),
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("Terminer et partager", fontWeight = FontWeight.Bold) }
            }
            status?.let { s ->
                Text(s.status, color = if (s.ok) PitColors.Green else PitColors.Muted, style = MaterialTheme.typography.bodySmall)
                if (s.file != null) {
                    Text("${s.file.name} — ${"%.1f".format(Locale.FRANCE, s.bytes / 1_048_576.0)} Mo", style = MaterialTheme.typography.labelSmall, color = PitColors.Muted)
                    s.missing.take(4).forEach { Text("· $it", style = MaterialTheme.typography.labelSmall, color = PitColors.Muted) }
                    if (s.ok) TextButton(onClick = { shareZip(context, s.file) }) { Text("Partager à nouveau") }
                }
            }
        }
    }
}
