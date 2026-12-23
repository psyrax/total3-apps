package cc.lab217.emvy

/** Known AIDs / RIDs and the payment environment names, from EMVy's `emvy/core/aids.py`. */
object Aids {
    const val PSE = "1PAY.SYS.DDF01"    // contact
    const val PPSE = "2PAY.SYS.DDF01"   // contactless

    val PSE_BYTES: ByteArray get() = PSE.toByteArray(Charsets.US_ASCII)
    val PPSE_BYTES: ByteArray get() = PPSE.toByteArray(Charsets.US_ASCII)

    /** RID (5 bytes) -> scheme. */
    val RIDS: Map<String, String> = mapOf(
        "A000000003" to "Visa",
        "A000000004" to "Mastercard",
        "A000000005" to "Mastercard (US Maestro)",
        "A000000025" to "American Express",
        "A000000065" to "JCB",
        "A000000152" to "Discover / Diners",
        "A000000324" to "Discover",
        "A000000333" to "UnionPay",
        "A000000277" to "Interac (CA)",
        "A000000228" to "SPAN2 (Saudi)",
        "A000000042" to "CB (Cartes Bancaires, FR)",
        "A000000098" to "Visa (US Debit)",
        "A000000620" to "eftpos (AU)",
        "A000000524" to "RuPay (IN)",
        "A000000724" to "Carnet",
    )

    /** Full AIDs used as the SELECT brute-force dictionary when PSE/PPSE list nothing. */
    val KNOWN_AIDS: Map<String, String> = linkedMapOf(
        "A0000000031010" to "Visa credit/debit",
        "A000000003101001" to "Visa credit",
        "A000000003101002" to "Visa debit",
        "A0000000032010" to "Visa Electron",
        "A0000000032020" to "Visa V PAY",
        "A0000000033010" to "Visa Interlink",
        "A0000000038010" to "Visa Plus",
        "A0000000038002" to "Visa Auth (US)",
        "A0000000041010" to "Mastercard credit/debit",
        "A0000000042010" to "Mastercard specific",
        "A0000000043060" to "Maestro",
        "A0000000043060012" to "Maestro UK",
        "A0000000046000" to "Cirrus",
        "A0000000048002" to "Mastercard Auth (US)",
        "A0000000050001" to "Maestro UK domestic",
        "A0000000050002" to "Solo",
        "A00000002501" to "American Express",
        "A000000025010402" to "Amex",
        "A000000025010701" to "Amex ExpressPay",
        "A0000000651010" to "JCB",
        "A0000001523010" to "Discover",
        "A0000001524010" to "Discover Zip",
        "A0000003330101" to "UnionPay debit",
        "A0000003330102" to "UnionPay credit",
        "A0000003331010" to "UnionPay",
        "A0000002771010" to "Interac",
        "A0000000429010" to "CB (Cartes Bancaires)",
        "A0000006200620" to "eftpos savings",
        "A0000005241010" to "RuPay",
        "A0000007241010" to "Carnet",
        "A0000003591010028001" to "Girocard (DE)",
        "A0000002281010" to "mada débito (SA)",
        "A0000002282010" to "mada crédito (SA)",
        "A000000333010101" to "UnionPay crédito/débito",
        "A000000333010102" to "UnionPay crédito",
        "A000000333010103" to "UnionPay quasi-crédito",
        "A0000000651020" to "JCB",
        "A0000000652010" to "JCB",
        "A0000000653010" to "JCB",
        "A0000000421010" to "CB (Cartes Bancaires)",
        "A0000000422010" to "CB (Cartes Bancaires)",
        "A0000000423010" to "CB (Cartes Bancaires)",
        "A00000000101" to "Global Platform card manager",
        "A0000001510000" to "GlobalPlatform ISD",
    )

    /**
     * GlobalPlatform card manager / Issuer Security Domain AIDs. They are not payment
     * applications, and on many JCOP cards selecting the ISD leaves it selected until the card is
     * reset (every later SELECT returns 6A82), so the brute-force dictionary never tries them.
     */
    val NOT_BRUTEFORCED: Set<String> = setOf("A00000000101", "A0000001510000")

    fun ridScheme(aidHex: String): String {
        val aid = aidHex.uppercase().replace(" ", "")
        KNOWN_AIDS[aid]?.let { return it }
        return RIDS[aid.take(10)] ?: "Desconocido"
    }

    /** Scheme from the first digits of a PAN (magstripe / cardholder data). */
    fun panScheme(pan: String): String {
        val p = pan.filter { it.isDigit() }
        return when {
            p.startsWith("4") -> "Visa"
            p.length >= 2 && p.substring(0, 2) in listOf("51", "52", "53", "54", "55") -> "Mastercard"
            p.length >= 4 && p.substring(0, 4).toInt() in 2221..2720 -> "Mastercard"
            p.length >= 4 && p.substring(0, 4) in listOf("5018", "5020", "5038", "6304") -> "Maestro"
            p.length >= 2 && p.substring(0, 2) in listOf("34", "37") -> "American Express"
            p.length >= 4 && p.substring(0, 4).toInt() in 3528..3589 -> "JCB"
            p.length >= 4 && p.substring(0, 4) in listOf("6011", "6440", "6500", "6501") -> "Discover"
            p.startsWith("62") -> "UnionPay"
            p.startsWith("36") || p.startsWith("300") || p.startsWith("309") || p.startsWith("38") -> "Diners / Discover"
            else -> "Desconocido"
        }
    }
}
