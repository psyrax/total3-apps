package cc.lab217.emvy

/**
 * EMV security assessment: AIP / AUC / TTQ capabilities, CVM list, ODA inventory and findings.
 * Ported from EMVy's `emvy/core/analyze.py`. Works on any TLV list (the explorer's all_tlvs()).
 */
object Analyze {
    class Assessment(
        val aip: List<Bits.Flag>,
        val auc: List<Bits.Flag>,
        val ttq: List<Bits.Flag>,
        val cvm: Cvm.CvmList?,
        val oda: Oda.Report,
        val findings: List<String>,
        val certReport: String? = null,
    ) {
        /** Lines for the screen: heading + text. */
        fun report(): List<Pair<String, String>> {
            val out = ArrayList<Pair<String, String>>()
            out.add("Capacidades (AIP)" to (Bits.setFlags(aip).joinToString(", ").ifEmpty { "(ninguna)" }))
            if (auc.isNotEmpty()) {
                out.add("Uso permitido (AUC)" to (Bits.setFlags(auc).joinToString(", ").ifEmpty { "(sin restricciones)" }))
            }
            if (ttq.isNotEmpty()) {
                out.add("Terminal contactless (TTQ)" to (Bits.setFlags(ttq).joinToString(", ").ifEmpty { "(ninguna)" }))
            }
            if (cvm != null) {
                val lines = cvm.rules.joinToString("\n") { r ->
                    "· ${r.codeName}  [cond: ${r.conditionName}]" + if (r.applyNextIfFails) "  →siguiente-si-falla" else ""
                }
                out.add("CVM (verificación de titular)" to lines)
            } else {
                out.add("CVM (verificación de titular)" to "(sin lista CVM / tag 8E)")
            }
            val o = oda
            val odaTxt = buildString {
                append("métodos: ").append(o.methodsSupported.joinToString(", ").ifEmpty { "(ninguno en AIP)" }).append('\n')
                append("presentes: ").append(o.present.keys.sorted().joinToString(", ").ifEmpty { "(ninguno)" }).append('\n')
                append("SDA listo: ").append(if (o.sdaReady) "sí" else "no")
                    .append("   DDA listo: ").append(if (o.ddaReady) "sí" else "no").append('\n')
                if (o.caKeyBits != null) append("clave CA ~${o.caKeyBits} bits · emisor ~${o.issuerKeyBits ?: "?"} bits")
            }.trim()
            out.add("ODA (autenticación offline)" to odaTxt)
            certReport?.takeIf { it.isNotBlank() }?.let { out.add("Cadena de certificados (CA → emisor → tarjeta)" to it) }
            if (findings.isNotEmpty()) out.add("Hallazgos" to findings.joinToString("\n") { "! $it" })
            return out
        }
    }

    fun assess(
        tlvs: List<Tlv>,
        rid: String = "",
        caKeys: List<Settings.CaKey> = emptyList(),
        app: AppDump? = null,
    ): Assessment {
        fun find(tag: String): ByteArray? = tlvs.firstNotNullOfOrNull { it.find(tag) }?.value
        val aipBytes = find("82") ?: ByteArray(0)
        val aip = Bits.decodeAip(aipBytes)
        val auc = find("9F07")?.let { Bits.decodeAuc(it) } ?: emptyList()
        val ttq = find("9F66")?.let { Bits.decodeTtq(it) } ?: emptyList()
        val cvm = find("8E")?.let { Cvm.parseList(it) }
        val oda = Oda.report(tlvs)
        // The whole chain when the application is at hand (it carries the AFL and the records
        // the certificates sign); the single-certificate check otherwise.
        val cert = if (app != null) Oda.verifyChain(app, tlvs, caKeys).joinToString("\n")
        else if (rid.isNotEmpty()) Oda.verifyIssuerCert(tlvs, rid, Capk.merged(caKeys)) else null
        val findings = ArrayList<String>()
        cvm?.let { findings.addAll(it.risks()) }
        findings.addAll(oda.notes)
        // TPV-specific: does the magstripe service code declare chip support while the card has a chip app?
        val track2 = find("57")
        if (track2 != null && aipBytes.isNotEmpty()) {
            val t2 = Track.parseTrack2Emv(track2)
            if (t2 != null && t2.serviceCode.length == 3 && t2.serviceCode[0] !in "267") {
                findings.add("El service code de la pista (${t2.serviceCode}) declara tarjeta SIN chip → un terminal podría degradar a banda")
            }
        }
        return Assessment(aip, auc, ttq, cvm, oda, findings, cert)
    }
}
