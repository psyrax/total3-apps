package cc.lab217.emvy

import org.json.JSONObject

/**
 * PED (secure processor) operations through Lab Master's agent (`{"op":"ped", ...}`).
 *
 * The agent reaches the PED through `labrootd` → `/dev/socket/posild`, because posrelay
 * refuses every PED id for apps (63, 86, 128-157, 241, 65528-65535).
 *
 * What this unit answers (measured 2026-12-22):
 * - loaded keys: TIK index 1 (KCV) and DUKPT group 1 (KSN); the rest is empty;
 * - DUKPT MAC (PED_GET_MAC_DUKPT) and DUKPT DES (PED_DUKPT_DES) work and return cryptograms;
 * - PED_GET_PIN_BLOCK answers POSIL GENERIC_FAILURE in this state;
 * - PED_CALC_DES answers SP 0xFED3 (no TLK/TMK loaded).
 *
 * The key itself is never read: the SP returns KCV, KSN and the result of operations it does
 * internally with its keys.
 */
object Ped {

    class Unsupported(message: String) : Exception(message)

    class Slot(val type: Int, val index: Int, val kcv: String) {
        val typeName: String get() = KEY_TYPES[type] ?: "tipo $type"
    }

    class Group(val group: Int, val ksn: String)

    class Inventory(
        val spVersion: String?,
        val pedState: String?,
        val selfCheck: String?,
        val slots: List<Slot>,
        val groups: List<Group>,
        val notes: List<String>,
    )

    class MacResult(val data: String, val mac: String, val ksn: String)
    class DukptResult(val result: String, val ksn: String)

    /** Key types as POIHsmManage numbers them (PED_TLK=1 … PED_TRK=17). */
    val KEY_TYPES: Map<Int, String> = linkedMapOf(
        1 to "TLK (transporte)",
        2 to "TMK (maestra)",
        3 to "TPK (PIN)",
        4 to "TAK (MAC)",
        5 to "TDK (datos)",
        6 to "TEK",
        7 to "TIK (DUKPT inicial)",
        9 to "TTK",
        17 to "TRK",
    )

    val PED_STATES: Map<Int, String> = linkedMapOf(
        0 to "PED_BLANK", 1 to "PED_TBLANK", 2 to "PED_NORMAL", 3 to "PED_TAMPERED",
    )

    private fun ask(body: JSONObject, timeoutMs: Int): JSONObject {
        val res = Agent.call(body.put("op", "ped"), timeoutMs)
        if (!res.optBoolean("ok")) {
            val error = res.optString("error")
            if (error.contains("unknown op", true)) {
                throw Unsupported(
                    "Esta versión de Lab Master no expone la operación 'ped'. " +
                        "Hace falta Lab Master con el módulo del PED y labrootd."
                )
            }
            throw Agent.Down(error.ifEmpty { "el agente rechazó la consulta" })
        }
        return res
    }

    /** Version/state line of the SP: `ascii` ("SP_V1.01.040 … PEDSTA=2") and state name. */
    fun version(): JSONObject = ask(JSONObject().put("what", "version"), 8_000)

    /** Hardware self-test. Mask 16 = key store; 255 = everything. Non-destructive. */
    fun selfCheck(mask: Int = 16): String {
        val r = ask(JSONObject().put("what", "selfcheck").put("mask", mask), 20_000)
        return if (r.optInt("code") == 0) "sin fallos" else "código ${r.optInt("code")}"
    }

    /** Walks key types / indices and DUKPT groups and reports what is loaded. */
    fun inventory(maxIndex: Int = 8, maxGroup: Int = 16, onStep: (String) -> Unit = {}): Inventory {
        val notes = ArrayList<String>()
        onStep("versión del procesador seguro")
        val ver = runCatching { version() }.getOrElse { notes.add("versión: ${it.message}"); null }
        onStep("autotest del almacén de llaves")
        val check = runCatching { selfCheck(16) }.getOrElse { notes.add("autotest: ${it.message}"); null }

        onStep("recorriendo slots y grupos")
        val res = ask(
            JSONObject().put("what", "inventory").put("maxIndex", maxIndex).put("maxGroup", maxGroup),
            60_000,
        )
        val slots = ArrayList<Slot>()
        res.optJSONArray("slots")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                slots.add(Slot(o.optInt("type"), o.optInt("index"), o.optString("kcv")))
            }
        }
        val dukpt = ArrayList<Group>()
        res.optJSONArray("groups")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                dukpt.add(Group(o.optInt("group"), o.optString("ksn")))
            }
        }
        if (slots.isEmpty() && dukpt.isEmpty()) {
            notes.add("Ningún slot contestó: el PED está sin llaves o no acepta consultas en este estado.")
        }
        val st = ver?.optInt("pedState", -1) ?: -1
        val stName = if (st >= 0) PED_STATES[st] ?: "estado $st" else null
        return Inventory(
            spVersion = ver?.optString("ascii")?.ifBlank { null },
            pedState = stName,
            selfCheck = check,
            slots = slots,
            groups = dukpt,
            notes = notes,
        )
    }

    /** 8 random bytes from the SP's RNG (answer carries a 2-byte prefix 00 <len>). */
    fun random(length: Int = 8): String {
        val data = ask(JSONObject().put("what", "random").put("len", length), 8_000).optString("data")
        return if (data.length >= 4 && data.substring(0, 2) == "00") {
            val n = data.substring(2, 4).toIntOrNull() ?: return data
            data.substring(4, minOf(data.length, 4 + n * 2))
        } else data
    }

    /** DUKPT MAC (PED_GET_MAC_DUKPT) over [dataHex] with [group]; returns MAC and KSN. */
    fun mac(group: Int = 1, dataHex: String = "3132333435363738"): MacResult {
        val data = ask(
            JSONObject().put("what", "mac").put("group", group).put("mode", 0).put("data", dataHex),
            10_000,
        ).optString("data")
        val mLen = data.substring(0, 2).toInt(16)
        val mac = data.substring(2, 2 + mLen * 2)
        val kLen = data.substring(2 + mLen * 2, 4 + mLen * 2).toInt(16)
        val ksn = data.substring(4 + mLen * 2, 4 + mLen * 2 + kLen * 2)
        return MacResult(dataHex, mac, ksn)
    }

    /** DUKPT DES (PED_DUKPT_DES) with [group] and type (0 MAC, 1 DATA_REQUEST, 2 DATA_RESPONSE, 3 PIN). */
    fun dukpt(
        group: Int = 1,
        type: Int = 0,
        mode: Int = 0,
        ivHex: String = "",
        dataHex: String = "3132333435363738",
    ): DukptResult {
        val data = ask(
            JSONObject().put("what", "dukpt").put("group", group).put("type", type)
                .put("mode", mode).put("iv", ivHex).put("data", dataHex),
            10_000,
        ).optString("data")
        if (data.length < 24) return DukptResult(data, "")
        val ksn = data.substring(0, 20)
        val len = data.substring(22, 24).toInt(16)
        return DukptResult(data.substring(24, minOf(data.length, 24 + len * 2)), ksn)
    }

    /** Raw PED/POSIL request through the agent (id + args hex). */
    fun raw(cmd: Int, argsHex: String, timeoutMs: Int = 3_000): JSONObject =
        ask(JSONObject().put("what", "raw").put("cmd", cmd).put("args", argsHex).put("timeout", timeoutMs), timeoutMs + 4_000)

    /** Rows for the screen. */
    fun report(inv: Inventory): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        inv.spVersion?.let { out.add("Procesador seguro" to it) }
        inv.pedState?.let { out.add("Estado del PED" to it) }
        inv.selfCheck?.let { out.add("Autotest del almacén de llaves" to it) }
        out.add(
            "Slots cargados" to
                if (inv.slots.isEmpty()) "ninguno contestó"
                else inv.slots.joinToString("\n") { "${it.typeName} · índice ${it.index} · KCV ${it.kcv}" }
        )
        out.add(
            "Grupos DUKPT" to
                if (inv.groups.isEmpty()) "ninguno contestó"
                else inv.groups.joinToString("\n") { "grupo ${it.group} · KSN ${it.ksn}" }
        )
        if (inv.notes.isNotEmpty()) out.add("Notas" to inv.notes.joinToString("\n"))
        out.add(
            "Alcance" to
                "El PED usa sus llaves sin revelarlas: devuelve KCV, KSN y criptogramas. " +
                "Nada de esto es la llave; ninguna operación la escribe ni la exporta."
        )
        return out
    }
}
