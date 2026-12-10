package com.gt7pitwall.lab

import com.gt7pitwall.core.diagnostic.RdPack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * `lab rd-compare <A> <B> [rapport.md]` : compare deux captures, par exemple une trace GT7 1.72 et un diagnostic R&D
 * GT7 1.73. Chaque côté est un ZIP du diagnostic R&D (lit `decoded/field_census.json` et `context.json`) ou une trace
 * `.gt7trace` (recensement recalculé).
 *
 * Ce que la comparaison montre (MESURE) : tailles de paquets de chaque côté, octets toujours nuls d'un côté et non nuls
 * de l'autre (« apparus », « disparus »), répartition du rapport conseillé (quartet haut de 0x90), voitures 0x124
 * nouvelles. Ce qu'elle NE montre pas : la signification d'un octet. Un octet « apparu » est une piste, jamais un champ.
 * Attention : une différence peut venir de la voiture, du circuit ou du mode, pas de la version de GT7. Comparer des
 * captures faites dans les mêmes conditions.
 */
object RdCompare {
    class Side(val label: String, val census: JSONObject, val version: String?, val mode: String?)

    fun load(f: File): Side {
        if (f.name.endsWith(".zip")) {
            ZipFile(f).use { z ->
                fun json(n: String) = z.getEntry(n)?.let { JSONObject(z.getInputStream(it).readBytes().toString(Charsets.UTF_8)) }
                val census = json("decoded/field_census.json") ?: error("${f.name} : decoded/field_census.json absent (capture sans paquet ?)")
                val ctx = json("context.json")
                return Side(f.name, census, ctx?.optString("version_gt7_declaree")?.ifEmpty { null }, ctx?.optString("mode_declare"))
            }
        }
        return Side(f.name, RdPack.census(f), null, null)
    }

    fun run(a: File, b: File): JSONObject = compare(load(a), load(b))

    fun compare(a: Side, b: Side): JSONObject {
        val sa = a.census.getJSONObject("par_taille")
        val sb = b.census.getJSONObject("par_taille")
        val sizes = JSONObject()
        val common = sa.keySet().intersect(sb.keySet()).sortedBy { it.toInt() }
        (sa.keySet() + sb.keySet()).sortedBy { it.toInt() }.forEach { k ->
            sizes.put(k, JSONObject().put("A", sa.optJSONObject(k)?.optInt("paquets") ?: 0).put("B", sb.optJSONObject(k)?.optInt("paquets") ?: 0))
        }
        val bySize = JSONObject()
        for (k in common) {
            val na = sa.getJSONObject(k).getJSONArray("part_non_nulle_par_octet")
            val nb = sb.getJSONObject(k).getJSONArray("part_non_nulle_par_octet")
            val n = minOf(na.length(), nb.length())
            val appeared = (0 until n).filter { na.getDouble(it) == 0.0 && nb.getDouble(it) > 0.0 }
            val vanished = (0 until n).filter { na.getDouble(it) > 0.0 && nb.getDouble(it) == 0.0 }
            bySize.put(k, JSONObject()
                .put("octets_apparus_dans_B", JSONArray(ranges(appeared)))
                .put("octets_disparus_dans_B", JSONArray(ranges(vanished)))
                .put("detail_apparus", JSONArray(appeared.take(64).map { JSONObject().put("offset", "0x%X".format(it)).put("part_non_nulle_B", nb.getDouble(it)) })))
        }
        fun dist(c: JSONObject): JSONObject {
            val d = c.optJSONObject("rapport_conseille_quartet_haut_0x90") ?: JSONObject()
            val total = d.keySet().sumOf { d.getInt(it) }.coerceAtLeast(1)
            return JSONObject(d.keySet().associateWith { Math.round(d.getInt(it) * 1000.0 / total) / 10.0 })
        }
        val carsA = a.census.optJSONObject("voitures_0x124")?.keySet().orEmpty()
        val carsB = b.census.optJSONObject("voitures_0x124")?.keySet().orEmpty()
        return JSONObject()
            .put("A", JSONObject().put("fichier", a.label).put("version_gt7", a.version ?: "non déclarée").put("mode", a.mode ?: "non déclaré"))
            .put("B", JSONObject().put("fichier", b.label).put("version_gt7", b.version ?: "non déclarée").put("mode", b.mode ?: "non déclaré"))
            .put("tailles", sizes)
            .put("tailles_seulement_dans_B", JSONArray(sb.keySet().minus(sa.keySet()).sortedBy { it.toInt() }))
            .put("par_taille_commune", bySize)
            .put("rapport_conseille_pct", JSONObject().put("A", dist(a.census)).put("B", dist(b.census)))
            .put("voitures_0x124_nouvelles_dans_B", JSONArray(carsB.minus(carsA).sortedBy { it.toInt() }))
            .put("nature", "MESURE comparée ; aucune signification attribuée aux octets. Différence possible due à la voiture, au circuit ou au mode.")
    }

    private fun ranges(list: List<Int>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < list.size) {
            var j = i
            while (j + 1 < list.size && list[j + 1] == list[j] + 1) j++
            out += if (i == j) "0x%X".format(list[i]) else "0x%X-0x%X".format(list[i], list[j])
            i = j + 1
        }
        return out
    }

    fun markdown(o: JSONObject): String = buildString {
        appendLine("# Comparaison de captures (Diagnostic R&D)")
        appendLine()
        appendLine("- A : ${o.getJSONObject("A")}")
        appendLine("- B : ${o.getJSONObject("B")}")
        appendLine("- Tailles : ${o.getJSONObject("tailles")}")
        appendLine("- Tailles seulement dans B (format inconnu ?) : ${o.getJSONArray("tailles_seulement_dans_B")}")
        val p = o.getJSONObject("par_taille_commune")
        for (k in p.keySet().sortedBy { it.toInt() }) {
            appendLine("- $k octets : apparus dans B ${p.getJSONObject(k).getJSONArray("octets_apparus_dans_B")} ; disparus ${p.getJSONObject(k).getJSONArray("octets_disparus_dans_B")}")
        }
        appendLine("- Rapport conseillé (% des paquets, 15 = aucun) : ${o.getJSONObject("rapport_conseille_pct")}")
        appendLine("- Voitures 0x124 nouvelles dans B : ${o.getJSONArray("voitures_0x124_nouvelles_dans_B")}")
        appendLine()
        appendLine(o.getString("nature"))
    }
}
