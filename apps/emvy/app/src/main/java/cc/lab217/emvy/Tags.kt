package cc.lab217.emvy

/**
 * EMV / BER-TLV tag dictionary, ported from EMVy Controller's `emvy/core/tags.py`.
 * tag hex (uppercase) -> (name, format). fmt: b = binary/hex, n = numeric BCD, an/ans = ASCII,
 * cn = compressed numeric (PAN).
 */
object Tags {
    private data class Def(val name: String, val fmt: String)

    private val TAGS: Map<String, Def> = mapOf(
        "4F" to Def("AID - Application Identifier (tarjeta)", "b"),
        "50" to Def("Application Label", "ans"),
        "57" to Def("Track 2 Equivalent Data", "b"),
        "5A" to Def("Application PAN", "cn"),
        "5F20" to Def("Cardholder Name", "ans"),
        "5F24" to Def("Application Expiration Date (YYMMDD)", "n"),
        "5F25" to Def("Application Effective Date (YYMMDD)", "n"),
        "5F28" to Def("Issuer Country Code", "n"),
        "5F2A" to Def("Transaction Currency Code", "n"),
        "5F2D" to Def("Language Preference", "an"),
        "5F30" to Def("Service Code", "n"),
        "5F34" to Def("Application PAN Sequence Number", "n"),
        "5F36" to Def("Transaction Currency Exponent", "n"),
        "5F50" to Def("Issuer URL", "ans"),
        "5F53" to Def("IBAN", "b"),
        "5F54" to Def("Bank Identifier Code (BIC)", "ans"),
        "5F55" to Def("Issuer Country Code (alpha2)", "an"),
        "5F56" to Def("Issuer Country Code (alpha3)", "an"),
        "61" to Def("Application Template (directorio)", "b"),
        "6F" to Def("FCI Template", "b"),
        "70" to Def("READ RECORD Response Template / AEF", "b"),
        "71" to Def("Issuer Script Template 1", "b"),
        "72" to Def("Issuer Script Template 2", "b"),
        "73" to Def("Directory Discretionary Template", "b"),
        "77" to Def("Response Message Template Format 2", "b"),
        "80" to Def("Response Message Template Format 1", "b"),
        "81" to Def("Amount, Authorised (binary)", "b"),
        "82" to Def("Application Interchange Profile (AIP)", "b"),
        "83" to Def("Command Template (GPO)", "b"),
        "84" to Def("Dedicated File (DF) Name", "b"),
        "86" to Def("Issuer Script Command", "b"),
        "87" to Def("Application Priority Indicator", "b"),
        "88" to Def("Short File Identifier (SFI)", "b"),
        "89" to Def("Authorisation Code", "b"),
        "8A" to Def("Authorisation Response Code (ARC)", "an"),
        "8C" to Def("CDOL1 - Card Risk Mgmt Data Object List 1", "b"),
        "8D" to Def("CDOL2 - Card Risk Mgmt Data Object List 2", "b"),
        "8E" to Def("CVM List", "b"),
        "8F" to Def("Certification Authority Public Key Index (CA PK Index)", "b"),
        "90" to Def("Issuer Public Key Certificate", "b"),
        "91" to Def("Issuer Authentication Data", "b"),
        "92" to Def("Issuer Public Key Remainder", "b"),
        "93" to Def("Signed Static Application Data (SSAD)", "b"),
        "94" to Def("Application File Locator (AFL)", "b"),
        "95" to Def("Terminal Verification Results (TVR)", "b"),
        "97" to Def("Transaction Certificate Data Object List (TDOL)", "b"),
        "98" to Def("Transaction Certificate (TC) Hash Value", "b"),
        "99" to Def("Transaction PIN Data", "b"),
        "9A" to Def("Transaction Date (YYMMDD)", "n"),
        "9B" to Def("Transaction Status Information (TSI)", "b"),
        "9C" to Def("Transaction Type", "n"),
        "9D" to Def("DDF Name", "b"),
        "9F01" to Def("Acquirer Identifier", "n"),
        "9F02" to Def("Amount, Authorised (Numeric)", "n"),
        "9F03" to Def("Amount, Other (Numeric)", "n"),
        "9F04" to Def("Amount, Other (Binary)", "b"),
        "9F05" to Def("Application Discretionary Data", "b"),
        "9F06" to Def("AID - Application Identifier (terminal)", "b"),
        "9F07" to Def("Application Usage Control (AUC)", "b"),
        "9F08" to Def("Application Version Number (ICC)", "b"),
        "9F09" to Def("Application Version Number (Terminal)", "b"),
        "9F0B" to Def("Cardholder Name Extended", "ans"),
        "9F0D" to Def("Issuer Action Code - Default (IAC Default)", "b"),
        "9F0E" to Def("Issuer Action Code - Denial (IAC Denial)", "b"),
        "9F0F" to Def("Issuer Action Code - Online (IAC Online)", "b"),
        "9F10" to Def("Issuer Application Data (IAD)", "b"),
        "9F11" to Def("Issuer Code Table Index", "n"),
        "9F12" to Def("Application Preferred Name", "ans"),
        "9F13" to Def("Last Online ATC Register", "b"),
        "9F14" to Def("Lower Consecutive Offline Limit", "b"),
        "9F15" to Def("Merchant Category Code (MCC)", "n"),
        "9F16" to Def("Merchant Identifier", "ans"),
        "9F17" to Def("PIN Try Counter", "b"),
        "9F18" to Def("Issuer Script Identifier", "b"),
        "9F1A" to Def("Terminal Country Code", "n"),
        "9F1B" to Def("Terminal Floor Limit", "b"),
        "9F1C" to Def("Terminal Identification", "an"),
        "9F1D" to Def("Terminal Risk Management Data", "b"),
        "9F1E" to Def("Interface Device (IFD) Serial Number", "an"),
        "9F1F" to Def("Track 1 Discretionary Data", "ans"),
        "9F20" to Def("Track 2 Discretionary Data", "cn"),
        "9F21" to Def("Transaction Time (HHMMSS)", "n"),
        "9F22" to Def("CA Public Key Index (Terminal)", "b"),
        "9F23" to Def("Upper Consecutive Offline Limit", "b"),
        "9F26" to Def("Application Cryptogram (ARQC/TC/AAC)", "b"),
        "9F27" to Def("Cryptogram Information Data (CID)", "b"),
        "9F2A" to Def("Kernel Identifier", "b"),
        "9F2D" to Def("ICC PIN Encipherment Public Key Certificate", "b"),
        "9F2E" to Def("ICC PIN Encipherment Public Key Exponent", "b"),
        "9F2F" to Def("ICC PIN Encipherment Public Key Remainder", "b"),
        "9F32" to Def("Issuer Public Key Exponent", "b"),
        "9F33" to Def("Terminal Capabilities", "b"),
        "9F34" to Def("CVM Results", "b"),
        "9F35" to Def("Terminal Type", "n"),
        "9F36" to Def("Application Transaction Counter (ATC)", "b"),
        "9F37" to Def("Unpredictable Number (UN)", "b"),
        "9F38" to Def("Processing Options Data Object List (PDOL)", "b"),
        "9F39" to Def("Point-of-Service (POS) Entry Mode", "n"),
        "9F3A" to Def("Amount, Reference Currency", "b"),
        "9F3B" to Def("Application Reference Currency", "n"),
        "9F3C" to Def("Transaction Reference Currency Code", "n"),
        "9F3D" to Def("Transaction Reference Currency Exponent", "n"),
        "9F40" to Def("Additional Terminal Capabilities", "b"),
        "9F41" to Def("Transaction Sequence Counter", "n"),
        "9F42" to Def("Application Currency Code", "n"),
        "9F43" to Def("Application Reference Currency Exponent", "n"),
        "9F44" to Def("Application Currency Exponent", "n"),
        "9F45" to Def("Data Authentication Code", "b"),
        "9F46" to Def("ICC Public Key Certificate", "b"),
        "9F47" to Def("ICC Public Key Exponent", "b"),
        "9F48" to Def("ICC Public Key Remainder", "b"),
        "9F49" to Def("Dynamic Data Authentication DOL (DDOL)", "b"),
        "9F4A" to Def("Static Data Authentication Tag List (SDA Tag List)", "b"),
        "9F4B" to Def("Signed Dynamic Application Data (SDAD)", "b"),
        "9F4C" to Def("ICC Dynamic Number", "b"),
        "9F4D" to Def("Log Entry (SFI + nº registros)", "b"),
        "9F4E" to Def("Merchant Name and Location", "ans"),
        "9F4F" to Def("Log Format (transaction log)", "b"),
        "9F50" to Def("Offline Accumulator Balance", "b"),
        "9F51" to Def("Application Currency Code (contactless)", "n"),
        "9F52" to Def("Application Default Action (ADA)", "b"),
        "9F53" to Def("Consecutive Transaction Counter Intl Limit", "b"),
        "9F54" to Def("Cumulative Total Tx Amount Limit", "b"),
        "9F55" to Def("Geographic Indicator", "b"),
        "9F56" to Def("Issuer Authentication Indicator", "b"),
        "9F57" to Def("Issuer Country Code", "n"),
        "9F58" to Def("Lower Consecutive Offline Limit (card)", "b"),
        "9F59" to Def("Upper Consecutive Offline Limit (card)", "b"),
        "9F5A" to Def("Application Program Identifier", "b"),
        "9F5B" to Def("Issuer Script Results", "b"),
        "9F66" to Def("Terminal Transaction Qualifiers (TTQ)", "b"),
        "9F6C" to Def("Card Transaction Qualifiers (CTQ)", "b"),
        "9F6E" to Def("Form Factor Indicator / Third Party Data", "b"),
        "9F7C" to Def("Customer Exclusive Data (CED)", "b"),
        "9F7F" to Def("Ciclo de vida del chip (CPLC)", "b"),
        "A5" to Def("FCI Proprietary Template", "b"),
        "BF0C" to Def("FCI Issuer Discretionary Data", "b"),
        "DF" to Def("Issuer/Proprietario (RFU)", "b"),
    )

    fun name(tag: String): String {
        val t = tag.uppercase()
        TAGS[t]?.let { return it.name }
        return when {
            t.startsWith("DF") -> "Proprietary (emisor, DFxx)"
            t.startsWith("9F") || t.startsWith("BF") -> "Proprietary / desconocido"
            t.startsWith("BF") -> "Proprietary / desconocido"
            else -> "Desconocido"
        }
    }

    fun fmt(tag: String): String = TAGS[tag.uppercase()]?.fmt ?: "b"

    /** EMV Book 3: a tag is constructed when bit 6 (0x20) of its first byte is set. */
    fun isConstructed(tag: String): Boolean {
        val first = tag.take(2).toIntOrNull(16) ?: 0
        return first and 0x20 != 0
    }

    /** Value interpretation from the tag format (same rules as EMVy's `interpret_value`). */
    fun interpret(tag: String, value: ByteArray): String {
        val hex = Hex.of(value)
        if (value.isEmpty()) return "(vacío)"
        rich(tag.uppercase(), value)?.let { return it }
        return when (fmt(tag)) {
            "an", "ans" -> {
                val txt = Hex.text(value)
                if (txt.isNotEmpty()) "\"$txt\"" else hex
            }
            "cn" -> hex.trimEnd('F')
            else -> hex
        }
    }

    // ------------------------------------------------------------------ richer interpretations

    /** BCD amount in minor units -> "1234 (12.34)". */
    private fun bcdAmount(hex: String): String {
        val digits = hex.filter { it.isDigit() }.trimStart('0').ifEmpty { "0" }
        val n = digits.toLongOrNull() ?: return hex
        return "$hex ($digits = ${"%d.%02d".format(n / 100, n % 100)})"
    }

    private fun yymmdd(hex: String): String {
        if (hex.length != 6 || !hex.all { it.isDigit() }) return hex
        return "20${hex.substring(0, 2)}-${hex.substring(2, 4)}-${hex.substring(4, 6)}"
    }

    private fun hhmmss(hex: String): String {
        if (hex.length != 6 || !hex.all { it.isDigit() }) return hex
        return "${hex.substring(0, 2)}:${hex.substring(2, 4)}:${hex.substring(4, 6)}"
    }

    private fun txType(hex: String): String {
        val t = when (hex.uppercase()) {
            "00" -> "compra"
            "01" -> "disposición de efectivo"
            "09" -> "compra con cashback"
            "20" -> "devolución"
            "19" -> "compra con cashback (variante)"
            else -> null
        }
        return if (t != null) "$hex ($t)" else hex
    }

    private fun rich(tag: String, v: ByteArray): String? {
        val hex = Hex.of(v)
        return when (tag) {
            "9F02", "9F03", "9F04", "9F3A" -> bcdAmount(hex)
            "9A" -> yymmdd(hex)
            "5F24" -> "caduca " + yymmdd(hex)
            "5F25" -> "efectiva " + yymmdd(hex)
            "9F21" -> hhmmss(hex)
            "9C" -> txType(hex)
            "82" -> Bits.setFlags(Bits.decodeAip(v)).joinToString(", ").ifEmpty { hex }
            "9F66" -> Bits.setFlags(Bits.decodeTtq(v)).joinToString(", ").ifEmpty { hex }
            "9F07" -> Bits.setFlags(Bits.decodeAuc(v)).joinToString(", ").ifEmpty { "(sin restricciones)" }
            "8E" -> Cvm.parseList(v)?.let { c ->
                "X ${c.amountX} / Y ${c.amountY} · " + c.rules.joinToString("; ") { "${it.codeName} [${it.conditionName}]" }
            } ?: hex
            "9F36", "9F13", "9F17", "9F41" -> hex.dropWhile { it == '0' }.ifEmpty { "0" }
            "9F4F" -> TlvCodec.parseDol(v).joinToString(" ") { "${it.first}/${it.second}" }
            "87" -> (v[0].toInt() and 0x0F).toString()
            else -> null
        }
    }
}
