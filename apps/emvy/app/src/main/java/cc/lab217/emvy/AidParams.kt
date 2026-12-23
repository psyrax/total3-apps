package cc.lab217.emvy

/**
 * Per-AID terminal parameters as an acquirer actually configures them, extracted from the tables
 * a stock payment app ships for this terminal. They matter because a card answers the GPO with
 * what the terminal claims to be: the same chip returns a different AFL, a different CVM list
 * and sometimes records that a generic profile never sees.
 *
 * Generated from clip_re/emv_tables/aid_table.json; do not hand-edit.
 */
object AidParams {
    class P(
        val aid: String,
        val name: String,
        /** Terminal Capabilities, 9F33. */
        val capabilities: String?,
        /** Additional Terminal Capabilities, 9F40. */
        val addCapabilities: String?,
        /** Terminal Transaction Qualifiers, 9F66 (contactless). */
        val ttq: String?,
        val ddol: String?,
        val tacDenial: String?,
        val tacOnline: String?,
        val clssFloorLimit: Long,
        val clssCvmLimit: Long,
        val clssTxnLimit: Long,
        val txnLimit: Long,
    )

    val TABLE: List<P> = listOf(
        P("A0000000031010", "VISA Debit/Credit (Classic)", "E0B8C8", "FF80F0F001", "32C04000", "9F3704", "0010000000", "FC50A8F800", 0L, 40000L, 99999999L, 1000000L),
        P("A0000000032010", "VISA Electron", "E0B8C8", "FF80F0F001", "32C04000", "9F3704", "0010000000", "FC50A8F800", 0L, 40000L, 99999999L, 1000000L),
        P("A0000000041010", "MasterCard Credit/Debit (Global)", "E0B8C8", "FF80F0F001", "00", "9F3704", "0000000000", "FE50B88000", 0L, 40000L, 99999999L, 1000000L),
        P("A00000002501", "American Express", "E0B8C8", "FF80F0F001", "00", "9F3704", "0010000000", "DE00FC9800", 0L, 99999999L, 99999999L, 99999999L),
        P("A0000000651010", "JCB Credit", "E0B8C8", "FF80F0F001", "00", "9F3704", "0010000000", "DC4004F800", 40000L, 40000L, 40000L, 1000000L),
        P("A0000000980840", "US DEBIT", null, null, "00", "9F3704", "10000000", "DC4004F800", 40000L, 40000L, 40000L, 1000000L),
        P("A0000001523010", "Discover Credit", "E0B8C8", "FF80F0F001", "32C04000", "9F3704", "0010000000", "FCE09CF800", 0L, 40000L, 99999999L, 99999999L),
        P("A0000001524010", "Discover Debit", "E0B8C8", "FF80F0F001", "32C04000", "9F3704", "0010000000", "FCE09CF800", 0L, 40000L, 99999999L, 99999999L),
        P("A0000003330101", "China Unionpay", null, null, "00", "9F3704", "10000000", "DC4004F800", 40000L, 40000L, 40000L, 1000000L),
        P("A000000333010101", "UnionPay Debit", null, null, "00", "9F3704", "10000000", "DC4004F800", 40000L, 40000L, 40000L, 1000000L),
        P("A0000005241010", "RuPay", null, null, "00", "9F3704", "10000000", "DC4004F800", 40000L, 40000L, 40000L, 1000000L),
        P("A0000007241010", "Carnet Credit", "E0B8C8", "FF80F0F001", "00", "9F3704", "0010000000", "DC4004F800", 0L, 40000L, 40000L, 1000000L),
        P("A0000007242010", "Carnet Debit", "E0B8C8", "FF80F0F001", "00", "9F3704", "0010000000", "DC4004F800", 0L, 40000L, 40000L, 1000000L),
    )

    /** Longest matching AID, so A000000333010101 wins over A0000003330101. */
    fun forAid(aid: String): P? {
        val want = aid.uppercase()
        return TABLE.filter { want.startsWith(it.aid) }.maxByOrNull { it.aid.length }
    }

    /**
     * Terminal profile overrides for an AID: what the acquirer would send. Merged on top of the
     * app's own profile, never replacing a value the operator typed in CONFIGURACIÓN.
     */
    fun profileFor(aid: String): Map<String, ByteArray> {
        val p = forAid(aid) ?: return emptyMap()
        val out = LinkedHashMap<String, ByteArray>()
        p.capabilities?.let { Hex.bytesOrNull(it)?.let { b -> out["9F33"] = b } }
        p.addCapabilities?.let { Hex.bytesOrNull(it)?.let { b -> out["9F40"] = b } }
        p.ttq?.let { Hex.bytesOrNull(it)?.let { b -> if (b.size == 4) out["9F66"] = b } }
        return out
    }

    fun describe(aid: String): List<Pair<String, String>> {
        val p = forAid(aid) ?: return emptyList()
        val out = ArrayList<Pair<String, String>>()
        out.add("Parámetros del adquirente" to p.name)
        p.capabilities?.let { out.add("Capacidades del terminal (9F33)" to it) }
        p.addCapabilities?.let { out.add("Capacidades adicionales (9F40)" to it) }
        p.ttq?.let { out.add("TTQ (9F66)" to it) }
        p.ddol?.let { out.add("DDOL" to it) }
        if (p.tacDenial != null || p.tacOnline != null) {
            out.add("TAC denegación / en línea" to "${p.tacDenial ?: "-"} / ${p.tacOnline ?: "-"}")
        }
        if (p.clssTxnLimit > 0 || p.clssCvmLimit > 0) {
            out.add("Límites sin contacto" to "piso ${p.clssFloorLimit} · CVM ${p.clssCvmLimit} · transacción ${p.clssTxnLimit}")
        }
        return out
    }
}
