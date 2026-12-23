package cc.lab217.emvy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Writes the EMVy Controller project layout into the app's external files
 * (`Android/data/cc.lab217.emvy/files/emvy/emvy-tpv/`): project.json, captures/<name>.json
 * (CardDump), sessions/<sid>.json (LogSession) and sessions/sessions.hexlog (PC/SC style).
 * A capture pulls out of the device with `adb pull` and opens in the desktop EMVy Controller.
 */
object Store {
    const val PROJECT = "emvy-tpv"

    class Saved(val capture: File?, val sessionId: String?, val dir: File)

    fun projectDir(context: Context): File =
        File(context.getExternalFilesDir(null), "emvy/$PROJECT").apply { mkdirs() }

    private fun isoDate(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    fun ensureProject(dir: File) {
        dir.mkdirs()
        listOf("captures", "sessions", "logs", "artifacts", "sim").forEach { File(dir, it).mkdirs() }
        val manifest = File(dir, "project.json")
        if (!manifest.exists()) {
            writeAtomic(manifest, JSONObject()
                .put("name", PROJECT)
                .put("description", "Capturas de EMVy Controller TPV (Clip Total 3)")
                .put("created", isoDate())
                .put("reader", CardDump.READER)
                .toString(2))
        }
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.writeText(text)
            tmp.delete()
        }
    }

    private fun apduObject(cmd: ByteArray): JSONObject {
        val cla = cmd.getOrNull(0)?.toInt()?.and(0xFF) ?: 0
        val ins = cmd.getOrNull(1)?.toInt()?.and(0xFF) ?: 0
        val p1 = cmd.getOrNull(2)?.toInt()?.and(0xFF) ?: 0
        val p2 = cmd.getOrNull(3)?.toInt()?.and(0xFF) ?: 0
        var data = ""
        var le: Int? = null
        if (cmd.size == 5) {
            le = cmd[4].toInt() and 0xFF
        } else if (cmd.size > 5) {
            val lc = cmd[4].toInt() and 0xFF
            if (cmd.size >= 5 + lc) {
                data = Hex.of(cmd.copyOfRange(5, 5 + lc))
                if (cmd.size > 5 + lc) le = cmd[5 + lc].toInt() and 0xFF
            } else {
                data = Hex.of(cmd.copyOfRange(5, cmd.size))
            }
        }
        return JSONObject().put("cla", cla).put("ins", ins).put("p1", p1).put("p2", p2)
            .put("data", data).put("le", le ?: JSONObject.NULL)
    }

    /** Writes the transcript as LogSession JSON + hexlog lines. Returns the session id or "". */
    fun writeSession(dir: File, transcript: List<Exchange>, atrHex: String?): String {
        val exchanges = transcript.filter { it.response.size >= 2 }
        if (exchanges.isEmpty()) return ""
        ensureProject(dir)
        val sid = UUID.randomUUID().toString().replace("-", "").take(8)
        val started = isoNow()
        val arr = JSONArray()
        val log = StringBuilder()
        log.append("# session $sid  started=$started  reader=${CardDump.READER}")
        if (!atrHex.isNullOrEmpty()) log.append("  atr=$atrHex")
        log.append("\n")
        var cumulative = 0L
        for (ex in exchanges) {
            val resp = ex.response
            val data = resp.copyOfRange(0, resp.size - 2)
            val sw1 = resp[resp.size - 2].toInt() and 0xFF
            val sw2 = resp[resp.size - 1].toInt() and 0xFF
            arr.put(JSONObject()
                .put("command", apduObject(ex.command))
                .put("response", JSONObject().put("data", Hex.of(data)).put("sw1", sw1).put("sw2", sw2))
                .put("t_ms", ex.tMs.toDouble())
                .put("notes", JSONArray()))
            cumulative += ex.tMs.coerceAtLeast(0)
            val t = "%05d".format(cumulative)
            log.append("$t  C  [$sid]  ${Hex.ofSpaced(ex.command)}\n")
            log.append("$t  R  [$sid]  ${Hex.ofSpaced(resp)}\n")
        }
        log.append("# end $sid  closed=$started\n")
        val session = JSONObject()
            .put("sid", sid).put("started", started).put("closed", started)
            .put("reader", CardDump.READER).put("atr", atrHex ?: "")
            .put("exchanges", arr)
        writeAtomic(File(File(dir, "sessions"), "$sid.json"), session.toString(2))
        val hexlog = File(File(dir, "sessions"), "sessions.hexlog")
        hexlog.appendText(log.toString())
        return sid
    }

    /** Saves a read: CardDump capture + its session. Returns files written. */
    fun saveRead(context: Context, result: Reader.ReadResult): Saved {
        val dir = projectDir(context)
        ensureProject(dir)
        val idPart = when {
            result.uid.isNotEmpty() -> result.uid.take(8)
            result.kind == "banda" -> "banda"
            else -> result.atr.take(8).ifEmpty { "card" }
        }
        val name = "${stamp()}-$idPart"
        val capture = File(File(dir, "captures"), "$name.json")
        writeAtomic(capture, result.dump.toJson().toString(2))
        val atr = result.dump.atr.ifEmpty { null }
        val sid = writeSession(dir, result.transcript, atr).ifEmpty { null }
        return Saved(capture, sid, dir)
    }

    /** Saves a console transcript as a session in the project. */
    /** Saves a raw SIM dump JSON under the project's sim/ folder; returns the file. */
    fun saveSim(context: Context, json: String): File {
        val dir = projectDir(context)
        ensureProject(dir)
        val target = File(File(dir, "sim").apply { mkdirs() }, stamp() + "-sim.json")
        writeAtomic(target, json)
        return target
    }

    fun saveSession(context: Context, transcript: List<Exchange>, atrHex: String?): String {
        val dir = projectDir(context)
        return writeSession(dir, transcript, atrHex)
    }

    fun listCaptures(context: Context): List<File> {
        val dir = File(projectDir(context), "captures")
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        return files.sortedByDescending { it.name }
    }

    fun loadCapture(file: File): CardDump? = runCatching { CardDump.fromJson(file.readText()) }.getOrNull()

    fun deleteAll(context: Context) {
        val dir = projectDir(context)
        File(dir, "captures").listFiles()?.forEach { it.delete() }
        File(dir, "sessions").listFiles()?.forEach { it.delete() }
    }

    fun summary(context: Context): String {
        val dir = projectDir(context)
        val caps = File(dir, "captures").listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0
        val sess = File(dir, "sessions").listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0
        return "capturas $caps · sesiones $sess"
    }
}
