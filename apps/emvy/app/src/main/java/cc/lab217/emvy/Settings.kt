package cc.lab217.emvy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * User customization of EMVy Controller TPV: terminal profile overrides (the values DOLs are
 * filled with), scan options, extra AIDs, APDU presets, flag-search patterns and CA public keys
 * for ODA issuer-certificate verification. Stored as JSON in SharedPreferences ("emvy.conf");
 * [parse] / [render] are pure so the text-area round trip is unit-tested.
 */
class Settings(
    val profile: Map<String, String> = emptyMap(),   // tag -> hex override; "AUTO"/empty means default
    val bruteForce: Boolean = true,
    val sweepRecords: Boolean = false,
    val getDataSweep: Boolean = true,
    val readLog: Boolean = true,
    val readCalypso: Boolean = true,
    val readNdef: Boolean = true,
    val customAids: List<Pair<String, String>> = emptyList(),
    val presets: List<Pair<String, String>> = emptyList(),
    val flagPatterns: List<String> = emptyList(),
    val caKeys: List<CaKey> = emptyList(),
) {
    data class CaKey(val rid: String, val index: String, val modulusHex: String, val exponent: Int, val label: String = "")

    fun withToggle(key: String, value: Boolean): Settings = when (key) {
        "bruteForce" -> Settings(profile, value, sweepRecords, getDataSweep, readLog, readCalypso, readNdef, customAids, presets, flagPatterns, caKeys)
        "sweepRecords" -> Settings(profile, bruteForce, value, getDataSweep, readLog, readCalypso, readNdef, customAids, presets, flagPatterns, caKeys)
        "getDataSweep" -> Settings(profile, bruteForce, sweepRecords, value, readLog, readCalypso, readNdef, customAids, presets, flagPatterns, caKeys)
        "readLog" -> Settings(profile, bruteForce, sweepRecords, getDataSweep, value, readCalypso, readNdef, customAids, presets, flagPatterns, caKeys)
        "readCalypso" -> Settings(profile, bruteForce, sweepRecords, getDataSweep, readLog, value, readNdef, customAids, presets, flagPatterns, caKeys)
        "readNdef" -> Settings(profile, bruteForce, sweepRecords, getDataSweep, readLog, readCalypso, value, customAids, presets, flagPatterns, caKeys)
        else -> this
    }

    /** Effective terminal profile: defaults (date/time/UN computed now) + overrides. */
    fun profileMap(): Map<String, ByteArray> {
        val base = LinkedHashMap(Emv.defaultProfile())
        for ((k, v) in profile) {
            val tag = k.uppercase().filter { it in "0123456789ABCDEF" }
            if (tag.isEmpty()) continue
            val bytes = Hex.bytesOrNull(v.filter { it in "0123456789ABCDEFabcdef" }.uppercase()) ?: continue
            if (bytes.isEmpty()) continue
            base[tag] = bytes
        }
        return base
    }

    /** Lines for the profile text area: effective value per tag, with "AUTO" for the live ones. */
    fun profileLines(): List<Pair<String, String>> {
        val defaults = Emv.defaultProfile()
        val out = ArrayList<Pair<String, String>>()
        for ((tag, _) in defaults) {
            val v = profile[tag]?.takeIf { it.isNotBlank() }
            out.add(tag to (v ?: if (tag in AUTO_TAGS) "AUTO" else Hex.of(defaults[tag] ?: ByteArray(0))))
        }
        for ((tag, v) in profile) {
            if (tag.uppercase() !in defaults) out.add(tag.uppercase() to v)
        }
        return out
    }

    /** Known AIDs + the user's own; the user's entry overrides the name of a known AID. */
    fun aidsMap(): Map<String, String> {
        val m = LinkedHashMap(Aids.KNOWN_AIDS)
        for ((rawAid, rawName) in customAids) {
            val aid = rawAid.uppercase().filter { it in "0123456789ABCDEF" }
            if (aid.length < 10 || aid.length % 2 != 0) continue
            m[aid] = rawName.ifBlank { "Personalizado" }
        }
        return m
    }

    fun bruteList(exclude: Set<String>): List<String> =
        aidsMap().keys.filter { it !in Aids.NOT_BRUTEFORCED && it !in exclude }

    fun presetsList(): List<Pair<String, String>> = ApduPresets.COMMON + presets

    fun flagPatternsList(): List<String> = Search.DEFAULT_PATTERNS + flagPatterns

    fun caKeyFor(rid: String, index: String): CaKey? =
        caKeys.firstOrNull { it.rid.equals(rid, ignoreCase = true) && it.index.equals(index, ignoreCase = true) }

    fun toJson(): JSONObject {
        val o = JSONObject()
        val p = JSONObject()
        for ((k, v) in profile) p.put(k.uppercase(), v)
        o.put("profile", p)
        o.put("opts", JSONObject()
            .put("bruteForce", bruteForce).put("sweepRecords", sweepRecords)
            .put("getDataSweep", getDataSweep).put("readLog", readLog)
            .put("readCalypso", readCalypso).put("readNdef", readNdef))
        fun pairs(list: List<Pair<String, String>>): JSONArray {
            val a = JSONArray()
            for ((x, y) in list) a.put(JSONArray().put(x).put(y))
            return a
        }
        o.put("aids", pairs(customAids))
        o.put("presets", pairs(presets))
        o.put("flags", JSONArray(flagPatterns))
        val ca = JSONArray()
        for (k in caKeys) ca.put(JSONObject().put("rid", k.rid).put("index", k.index)
            .put("mod", k.modulusHex).put("exp", k.exponent).put("label", k.label))
        o.put("ca", ca)
        return o
    }

    companion object {
        const val AUTO_TAGS_HINT = "9A = fecha (AUTO = hoy), 9F21 = hora, 9F37 = números aleatorios"
        val AUTO_TAGS: Set<String> = setOf("9A", "9F21", "9F37")
        const val PREFS = "emvy.conf"
        private const val KEY = "settings"

        fun default(): Settings = Settings()

        fun parse(text: String): Settings {
            val o = try { JSONObject(text) } catch (_: Exception) { return default() }
            val prof = LinkedHashMap<String, String>()
            o.optJSONObject("profile")?.let { p ->
                for (k in p.keys()) prof[k.uppercase()] = p.optString(k)
            }
            val opts = o.optJSONObject("opts")
            fun opt(name: String, def: Boolean) = opts?.optBoolean(name, def) ?: def
            fun pairs(name: String): List<Pair<String, String>> {
                val out = ArrayList<Pair<String, String>>()
                val arr = o.optJSONArray(name) ?: return out
                for (i in 0 until arr.length()) {
                    val pr = arr.optJSONArray(i) ?: continue
                    val x = pr.optString(0).trim()
                    if (x.isNotEmpty()) out.add(x to pr.optString(1))
                }
                return out
            }
            val flags = ArrayList<String>()
            o.optJSONArray("flags")?.let { arr -> for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { flags.add(it) } }
            val ca = ArrayList<CaKey>()
            o.optJSONArray("ca")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val mod = e.optString("mod").filter { it in "0123456789ABCDEFabcdef" }.uppercase()
                    if (mod.isEmpty() || e.optInt("exp", 0) <= 0) continue
                    ca.add(CaKey(e.optString("rid").uppercase(), e.optString("index").uppercase(), mod, e.optInt("exp"), e.optString("label")))
                }
            }
            return Settings(
                profile = prof,
                bruteForce = opt("bruteForce", true),
                sweepRecords = opt("sweepRecords", false),
                getDataSweep = opt("getDataSweep", true),
                readLog = opt("readLog", true),
                readCalypso = opt("readCalypso", true),
                readNdef = opt("readNdef", true),
                customAids = pairs("aids"),
                presets = pairs("presets"),
                flagPatterns = flags,
                caKeys = ca,
            )
        }

        fun load(ctx: Context): Settings {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return parse(prefs.getString(KEY, null) ?: return default())
        }

        fun save(ctx: Context, s: Settings) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, s.toJson().toString()).apply()
        }

        // ---- text-area parsers (one entry per line; '#' starts a comment) ----

        fun cleanLines(text: String): List<String> =
            text.lines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

        /** "TAG = HEX" lines; "AUTO"/empty drops the override (meaningful for 9A / 9F21 / 9F37). */
        fun parseProfile(text: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (line in cleanLines(text)) {
                val parts = line.split('=', limit = 2)
                val tag = parts[0].trim().uppercase().filter { it in "0123456789ABCDEF" }
                if (tag.length < 2 || tag.length > 4) continue
                val value = parts.getOrNull(1)?.trim()?.uppercase() ?: ""
                if (value.isEmpty() || value == "AUTO") continue
                val hex = value.filter { it in "0123456789ABCDEF" }
                if (hex.isEmpty() || hex.length % 2 != 0) continue
                out[tag] = hex
            }
            return out
        }

        /** "AID = Nombre" (name optional) lines. */
        fun parseAids(text: String): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            for (line in cleanLines(text)) {
                val parts = line.split('=', limit = 2)
                val aid = parts[0].trim().uppercase().filter { it in "0123456789ABCDEF" }
                if (aid.length < 10 || aid.length % 2 != 0) continue
                out.add(aid to (parts.getOrNull(1)?.trim() ?: ""))
            }
            return out
        }

        /** "NOMBRE = HEX" lines. */
        fun parsePresets(text: String): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            for (line in cleanLines(text)) {
                val parts = line.split('=', limit = 2)
                if (parts.size < 2) continue
                val name = parts[0].trim()
                val hex = parts[1].trim().uppercase().filter { it in "0123456789ABCDEF" }
                if (name.isEmpty() || hex.length < 8 || hex.length % 2 != 0) continue
                out.add(name to hex)
            }
            return out
        }

        fun parsePatterns(text: String): List<String> = cleanLines(text)

        /** "RID INDICE MODULO_HEX EXPONENTE [etiqueta]" lines (also accepts ':' or '=' as separators). */
        fun parseCaKeys(text: String): List<CaKey> {
            val out = ArrayList<CaKey>()
            for (line in cleanLines(text)) {
                val tok = line.replace(':', ' ').replace('=', ' ').split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (tok.size < 4) continue
                val rid = tok[0].uppercase().filter { it in "0123456789ABCDEF" }
                val index = tok[1].uppercase().filter { it in "0123456789ABCDEF" }
                val mod = tok[2].uppercase().filter { it in "0123456789ABCDEF" }
                val exp = tok[3].toIntOrNull() ?: continue
                if (rid.isEmpty() || index.isEmpty() || mod.isEmpty() || mod.length % 2 != 0 || exp <= 0) continue
                out.add(CaKey(rid, index, mod, exp, tok.drop(4).joinToString(" ")))
            }
            return out
        }

        fun textAids(list: List<Pair<String, String>>): String =
            list.joinToString("\n") { "${it.first}${if (it.second.isBlank()) "" else " = ${it.second}"}" }

        fun textPresets(list: List<Pair<String, String>>): String = list.joinToString("\n") { "${it.first} = ${it.second}" }

        fun textCaKeys(list: List<CaKey>): String =
            list.joinToString("\n") { "${it.rid} ${it.index} ${it.modulusHex} ${it.exponent}${if (it.label.isBlank()) "" else " ${it.label}"}" }

        fun textProfile(lines: List<Pair<String, String>>): String = lines.joinToString("\n") { "${it.first} = ${it.second}" }
    }
}
