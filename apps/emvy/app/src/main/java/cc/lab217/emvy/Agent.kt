package cc.lab217.emvy

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Lab Master's POSIL agent on 127.0.0.1:9091 (line-delimited JSON, one request per connection).
 * The system image admits `cc.lab217.labmaster` to `posrelay` but not this app, so the card
 * sessions live in the agent (`cardopen` / `cardapdu` / `cardclose`); the card gate
 * (`Apdu.refusal`) is enforced there too.
 */
object Agent {
    const val PORT = 9091
    const val LABMASTER_PACKAGE = "cc.lab217.labmaster"

    class Down(message: String) : Exception(message)

    fun call(request: JSONObject, timeoutMs: Int = 30_000): JSONObject {
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", PORT), 3_000)
                s.soTimeout = timeoutMs
                val out = s.getOutputStream()
                out.write((request.toString() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                val line = s.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
                    ?: throw Down("el agente cerró la conexión")
                return JSONObject(line)
            }
        } catch (e: Down) {
            throw e
        } catch (e: Exception) {
            throw Down(e.message ?: e.javaClass.simpleName)
        }
    }

    /** SIM/USIM command through the agent: it forwards to labrootd (root) and its helper. */
    fun sim(cmd: String, timeoutMs: Int = 90_000): JSONObject =
        call(JSONObject().put("op", "sim").put("cmd", cmd), timeoutMs)

    /** True when the agent answers on loopback. */
    fun status(): Boolean = try {
        call(JSONObject().put("op", "status"), 4_000).optBoolean("ok")
    } catch (_: Exception) {
        false
    }

    fun open(reader: String, waitMs: Long = 20_000, allowPin: Boolean = false, slot: Int = 1, slotParams: String = ""): JSONObject {
        val req = JSONObject().put("op", "cardopen").put("reader", reader)
            .put("wait_ms", waitMs).put("allow_pin", allowPin).put("slot", slot)
            .put("slot_params", slotParams)
        return call(req, (waitMs / 1000).toInt() * 1000 + 25_000)
    }

    class Line(val req: String, val rsp: ByteArray?, val silent: Boolean, val error: String?)

    /** One APDU on an open session. */
    fun apdu(sid: String, commandHex: String, timeoutMs: Int = 8_000): Line {
        val o = call(
            JSONObject().put("op", "cardapdu").put("sid", sid)
                .put("apdus", JSONArray().put(commandHex)),
            timeoutMs,
        )
        if (!o.optBoolean("ok")) return Line(commandHex, null, false, o.optString("error"))
        val line = o.optJSONArray("lines")?.optJSONObject(0)
            ?: return Line(commandHex, null, false, "sin respuesta del agente")
        if (line.has("error")) return Line(commandHex, null, false, line.optString("error"))
        if (line.optBoolean("silent")) return Line(commandHex, null, true, null)
        val rsp = Hex.bytesOrNull(line.optString("rsp"))
        return Line(commandHex, rsp, false, if (rsp == null) "respuesta vacía" else null)
    }

    /** Several APDUs in one request (console batches); the agent stops at the first error. */
    fun apdus(sid: String, commands: List<String>, timeoutMs: Int = 60_000): JSONArray {
        val arr = JSONArray()
        for (c in commands) arr.put(c)
        val o = call(JSONObject().put("op", "cardapdu").put("sid", sid).put("apdus", arr), timeoutMs)
        if (!o.optBoolean("ok")) throw Down(o.optString("error"))
        return o.optJSONArray("lines") ?: JSONArray()
    }

    fun close(sid: String) {
        runCatching { call(JSONObject().put("op", "cardclose").put("sid", sid), 15_000) }
    }

    fun sams(slotParams: String = ""): JSONObject =
        call(JSONObject().put("op", "sams").put("slot_params", slotParams), 30_000)

    fun print(text: String): JSONObject =
        call(JSONObject().put("op", "print").put("text", text), 90_000)
}
