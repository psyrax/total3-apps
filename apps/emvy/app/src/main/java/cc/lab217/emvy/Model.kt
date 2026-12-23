package cc.lab217.emvy

import org.json.JSONArray
import org.json.JSONObject

/**
 * EMVy Controller's `CardDump` (emvy/session/model.py): `{atr, atr_info, reader, applications[],
 * blobs[]}`. `toJson` emits exactly those five keys so the desktop app can load a capture with
 * `CardDump.from_json`. Each application entry follows `emvy/session/model.py::app_to_dict`.
 */
class AppDump(
    val aid: String,
    val label: String,
    val scheme: String,
    val source: String,
    val aip: String?,
    val afl: String?,
    val cardholder: Map<String, String>,
    val records: List<Emv.AppRecord>,
    val getData: Map<String, String>,
) {
    fun toJson(): JSONObject {
        val ch = JSONObject()
        for ((k, v) in cardholder) ch.put(k, v)
        val recs = JSONArray()
        for (r in records) {
            recs.put(JSONObject().put("sfi", r.sfi).put("record", r.record).put("hex", Hex.of(r.raw)))
        }
        val gd = JSONObject()
        for ((k, v) in getData) gd.put(k, v)
        return JSONObject()
            .put("aid", aid)
            .put("label", label)
            .put("scheme", scheme)
            .put("source", source)
            .put("aip", aip ?: JSONObject.NULL)
            .put("afl", afl ?: JSONObject.NULL)
            .put("cardholder", ch)
            .put("records", recs)
            .put("get_data", gd)
    }

    companion object {
        fun fromJson(o: JSONObject): AppDump {
            val ch = LinkedHashMap<String, String>()
            o.optJSONObject("cardholder")?.let { c ->
                for (k in c.keys()) ch[k] = c.optString(k)
            }
            val recs = ArrayList<Emv.AppRecord>()
            o.optJSONArray("records")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    val raw = Hex.bytesOrNull(r.optString("hex")) ?: continue
                    recs.add(Emv.AppRecord(r.optInt("sfi"), r.optInt("record"), raw))
                }
            }
            val gd = LinkedHashMap<String, String>()
            o.optJSONObject("get_data")?.let { g ->
                for (k in g.keys()) gd[k] = g.optString(k)
            }
            return AppDump(
                aid = o.optString("aid"),
                label = o.optString("label"),
                scheme = o.optString("scheme"),
                source = o.optString("source"),
                aip = if (o.isNull("aip")) null else o.optString("aip").ifEmpty { null },
                afl = if (o.isNull("afl")) null else o.optString("afl").ifEmpty { null },
                cardholder = ch,
                records = recs,
                getData = gd,
            )
        }
    }
}

class CardDump(
    val atr: String,
    val atrInfo: Map<String, String>,
    val reader: String,
    val applications: List<AppDump>,
    val blobs: List<Search.Blob>,
) {
    fun toJson(): JSONObject {
        val apps = JSONArray()
        for (a in applications) apps.put(a.toJson())
        val blobsArr = JSONArray()
        for (b in blobs) blobsArr.put(JSONObject().put("source", b.source).put("hex", b.hex))
        val ai = JSONObject()
        for ((k, v) in atrInfo) ai.put(k, v)
        return JSONObject()
            .put("atr", atr)
            .put("atr_info", ai)
            .put("reader", reader)
            .put("applications", apps)
            .put("blobs", blobsArr)
    }

    fun blobHex(source: String): String? = blobs.firstOrNull { it.source == source }?.hex

    /** Rebuilds the TLV list of one application: FCI, GPO, records and GET DATA values. */
    fun tlvsOf(app: AppDump): List<Tlv> {
        val out = ArrayList<Tlv>()
        blobHex("${app.aid}:FCI")?.let { hex -> Hex.bytesOrNull(hex)?.let { out.addAll(TlvCodec.parse(it)) } }
        blobHex("${app.aid}:GPO")?.let { hex -> Hex.bytesOrNull(hex)?.let { out.addAll(TlvCodec.parse(it)) } }
        for (r in app.records) out.addAll(r.tlvs)
        if (app.aip != null && out.none { it.find("82") != null }) {
            Hex.bytesOrNull(app.aip)?.let { out.add(Tlv("82", it)) }
        }
        for ((tag, hex) in app.getData) {
            Hex.bytesOrNull(hex)?.let { out.add(Tlv(tag, it)) }
        }
        return out
    }

    /** Swipe tracks recovered from the TRACK blobs, when the capture came from the stripe reader. */
    fun swipeTracks(): List<String> = (1..3).map { n ->
        val hex = blobHex("TRACK$n") ?: ""
        Hex.bytesOrNull(hex)?.let { String(it, Charsets.US_ASCII).trim() } ?: ""
    }

    companion object {
        const val READER = "Clip_Total_3"

        fun fromJson(text: String): CardDump {
            val o = JSONObject(text)
            val apps = ArrayList<AppDump>()
            o.optJSONArray("applications")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { apps.add(AppDump.fromJson(it)) }
            }
            val blobs = ArrayList<Search.Blob>()
            o.optJSONArray("blobs")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val b = arr.optJSONObject(i) ?: continue
                    blobs.add(Search.Blob(b.optString("source"), b.optString("hex")))
                }
            }
            val ai = LinkedHashMap<String, String>()
            o.optJSONObject("atr_info")?.let { a ->
                for (k in a.keys()) ai[k] = a.optString(k)
            }
            return CardDump(
                atr = o.optString("atr"),
                atrInfo = ai,
                reader = o.optString("reader"),
                applications = apps,
                blobs = blobs,
            )
        }
    }
}
