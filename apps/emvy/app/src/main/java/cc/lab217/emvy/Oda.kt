package cc.lab217.emvy

/**
 * Offline Data Authentication inventory and issuer-certificate recovery (RSA), ported from
 * EMVy's `emvy/core/oda.py`. Complete SDA/DDA verification needs the scheme's CA public key; the
 * inventory and weak-key heuristics work without it.
 */
object Oda {
    /** ODA tags (EMV Book 2/3) and their role. */
    val ODA_TAGS: Map<String, String> = linkedMapOf(
        "8F" to "Índice de CA pública",
        "90" to "Certificado de clave pública del emisor",
        "92" to "Resto de clave pública del emisor",
        "9F32" to "Exponente de clave pública del emisor",
        "9F46" to "Certificado de clave pública del ICC",
        "9F47" to "Exponente de clave pública del ICC",
        "9F48" to "Resto de clave pública del ICC",
        "93" to "Signed Static Application Data (SSAD)",
        "9F4A" to "SDA Tag List",
        "9F4B" to "Signed Dynamic Application Data (SDAD)",
    )

    class Report(
        val methodsSupported: List<String>,
        val present: Map<String, String>,
        val missingForSda: List<String>,
        val sdaReady: Boolean,
        val ddaReady: Boolean,
        val caIndex: String?,
        val caKeyBits: Int?,
        val issuerKeyBits: Int?,
        val notes: List<String>,
    )

    private fun bits(v: ByteArray?): Int? = if (v != null && v.isNotEmpty()) v.size * 8 else null

    fun report(tlvs: List<Tlv>): Report {
        val find = { tag: String -> tlvs.firstNotNullOfOrNull { it.find(tag) }?.value }
        val aip = find("82") ?: ByteArray(0)
        val methods = ArrayList<String>()
        if (aip.isNotEmpty()) {
            val b = aip[0].toInt() and 0xFF
            if (b and 0x40 != 0) methods.add("SDA")
            if (b and 0x20 != 0) methods.add("DDA")
            if (b and 0x01 != 0) methods.add("CDA")
        }
        val present = LinkedHashMap<String, String>()
        for ((tag, name) in ODA_TAGS) if (find(tag) != null) present[tag] = name

        val sdaNeeded = listOf("8F", "90", "9F32", "93")
        val missingSda = sdaNeeded.filter { it !in present }
        val sdaReady = missingSda.isEmpty()
        val ddaReady = listOf("8F", "90", "9F32", "9F46", "9F47").all { it in present }
        val caBits = bits(find("90"))
        val issuerBits = bits(find("9F46"))
        val notes = ArrayList<String>()
        for ((label, b) in listOf(
            "clave de CA (por cert emisor)" to caBits,
            "clave del emisor (por cert ICC)" to issuerBits,
        )) {
            if (b != null) {
                if (b < 1024) notes.add("$label: ~$b bits → DÉBIL (rota; esquemas exigen ≥1408)")
                else if (b < 1408) notes.add("$label: ~$b bits → obsoleta/mínima")
            }
        }
        if ("SDA" in methods && !ddaReady) {
            notes.add("Solo SDA (sin DDA/CDA): los datos estáticos son clonables/replayables")
        }
        return Report(
            methodsSupported = methods,
            present = present,
            missingForSda = missingSda,
            sdaReady = sdaReady,
            ddaReady = ddaReady,
            caIndex = find("8F")?.let { Hex.of(it) },
            caKeyBits = caBits,
            issuerKeyBits = issuerBits,
            notes = notes,
        )
    }

    class IssuerPublicKey(
        val headerOk: Boolean, val trailerOk: Boolean, val formatOk: Boolean, val hashOk: Boolean,
        val issuerId: String, val expiry: String, val serial: String,
        val modulus: ByteArray, val exponent: ByteArray,
    ) {
        val valid: Boolean get() = headerOk && trailerOk && formatOk && hashOk
        val keyBits: Int get() = modulus.size * 8
    }

    /**
     * Recovers and validates the issuer public key from certificate (tag 90) with the CA public
     * key (modulus, exponent) — EMV Book 2 §6.3. Returns null when the inputs are not usable.
     */
    fun recoverIssuerPk(
        cert90: ByteArray, exp9F32: ByteArray, caModulus: ByteArray, caExponent: Int,
        rem92: ByteArray = ByteArray(0),
    ): IssuerPublicKey? {
        val nCa = caModulus.size
        if (cert90.isEmpty() || cert90.size != nCa) return null
        val c = java.math.BigInteger(1, cert90)
        val m = java.math.BigInteger(1, caModulus)
        val recovered = c.modPow(java.math.BigInteger.valueOf(caExponent.toLong()), m).toByteArray()
        // left-pad to the CA modulus length (BigInteger drops leading zeros)
        val full = if (recovered.size < nCa) ByteArray(nCa - recovered.size) + recovered else recovered
            .copyOfRange(maxOf(0, recovered.size - nCa), recovered.size)
        val headerOk = (full[0].toInt() and 0xFF) == 0x6A
        val trailerOk = (full[nCa - 1].toInt() and 0xFF) == 0xBC
        val formatOk = (full[1].toInt() and 0xFF) == 0x02
        val issuerId = Hex.of(full.copyOfRange(2, 6))
        val expiry = Hex.of(full.copyOfRange(6, 8))
        val serial = Hex.of(full.copyOfRange(8, 11))
        val nI = full[13].toInt() and 0xFF
        val leftmost = full.copyOfRange(15, nCa - 21)
        val modulus = if (nI <= leftmost.size) leftmost.copyOfRange(0, nI)
        else leftmost + rem92.copyOfRange(0, minOf(rem92.size, nI - leftmost.size))
        val hashInput = full.copyOfRange(1, nCa - 21) + rem92 + exp9F32
        val digest = java.security.MessageDigest.getInstance("SHA-1").digest(hashInput)
        val hashOk = digest.contentEquals(full.copyOfRange(nCa - 21, nCa - 1))
        return IssuerPublicKey(headerOk, trailerOk, formatOk, hashOk, issuerId, expiry, serial, modulus, exp9F32)
    }

    /**
     * Verifies the issuer public key certificate (tags 90 / 9F32 / 92) against a CA public key
     * chosen by RID + index (EMV Book 2 §6.3). Returns a Spanish report line (or null if the card
     * carries no issuer certificate).
     */
    fun verifyIssuerCert(tlvs: List<Tlv>, rid: String, caKeys: List<Settings.CaKey>): String? {
        fun find(tag: String): ByteArray? = tlvs.firstNotNullOfOrNull { it.find(tag) }?.value
        val cert = find("90") ?: return null
        val idx = find("8F")?.let { Hex.of(it) } ?: return "Certificado de emisor presente sin índice de CA (8F)"
        val expB = find("9F32") ?: return "Certificado de emisor presente sin exponente (9F32)"
        val key = caKeys.firstOrNull { it.rid.equals(rid, ignoreCase = true) && it.index.equals(idx, ignoreCase = true) }
            ?: return "Certificado del emisor presente (índice $idx) pero no hay clave CA $rid/$idx en CONFIGURACIÓN"
        val caMod = Hex.bytesOrNull(key.modulusHex) ?: return "La clave CA $rid/$idx tiene un módulo inválido"
        val pk = recoverIssuerPk(cert, expB, caMod, key.exponent, find("92") ?: ByteArray(0))
            ?: return "Certificado del emisor no recuperable con la clave CA $rid/$idx (tamaño no coincide)"
        return buildString {
            append(if (pk.valid) "Certificado del emisor VÁLIDO" else "Certificado del emisor INVÁLIDO")
            append(" (cabecera ${pk.headerOk}, formato ${pk.formatOk}, hash ${pk.hashOk}, cola ${pk.trailerOk})\n")
            append("emisor ${pk.issuerId} · caducidad ${pk.expiry} · serie ${pk.serial} · clave del emisor ~${pk.keyBits} bits")
        }
    }

    // --- chain: issuer key -> ICC key / SSAD -------------------------------------------------

    /**
     * Static data to be authenticated (Book 2 §5.4): for every AFL entry, its first
     * `offlineAuth` records; value of the 70 template for SFI 1..10, the whole record above.
     * The AFL is parsed by [Emv.parseAfl], so no guessing is needed here.
     */
    fun staticData(app: AppDump): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val entries = Hex.bytesOrNull(app.afl ?: "")?.let { Emv.parseAfl(it) } ?: emptyList()
        for (entry in entries) {
            if (entry.offlineAuth <= 0) continue
            for (number in entry.first until entry.first + entry.offlineAuth) {
                val record = app.records.firstOrNull { it.sfi == entry.sfi && it.record == number } ?: continue
                if (entry.sfi in 1..10) {
                    val template = TlvCodec.parse(record.raw).firstOrNull { it.tag.equals("70", true) }
                    if (template != null) out.write(template.value) else out.write(record.raw)
                } else {
                    out.write(record.raw)
                }
            }
        }
        val sdaList = app.records.firstNotNullOfOrNull { r -> r.tlvs.firstNotNullOfOrNull { it.find("9F4A") } }?.value
        if (sdaList != null && sdaList.any { (it.toInt() and 0xFF) == 0x82 }) {
            Hex.bytesOrNull(app.aip ?: "")?.let { out.write(it) }
        }
        return out.toByteArray()
    }

    private fun recover(certificate: ByteArray, exponent: ByteArray, modulus: ByteArray): ByteArray? {
        if (certificate.isEmpty() || certificate.size != modulus.size) return null
        val recovered = java.math.BigInteger(1, certificate)
            .modPow(java.math.BigInteger(1, exponent), java.math.BigInteger(1, modulus))
            .toByteArray()
        val trimmed = if (recovered.size > modulus.size) recovered.copyOfRange(recovered.size - modulus.size, recovered.size) else recovered
        return if (trimmed.size < modulus.size) ByteArray(modulus.size - trimmed.size) + trimmed else trimmed
    }

    private fun sha1(vararg parts: ByteArray): ByteArray {
        val d = java.security.MessageDigest.getInstance("SHA-1")
        parts.forEach { d.update(it) }
        return d.digest()
    }

    /** Signed Static Application Data (tag 93) checked with the issuer key. */
    fun verifySda(issuerModulus: ByteArray, issuerExponent: ByteArray, ssad: ByteArray, staticData: ByteArray): String {
        val full = recover(ssad, issuerExponent, issuerModulus)
            ?: return "SSAD (93) no recuperable: ${ssad.size} bytes frente a una clave de ${issuerModulus.size}"
        val n = full.size
        if ((full[0].toInt() and 0xFF) != 0x6A) return "SSAD: cabecera ${"%02X".format(full[0])} en vez de 6A"
        if ((full[1].toInt() and 0xFF) != 0x03) return "SSAD: formato ${"%02X".format(full[1])} en vez de 03"
        if ((full[n - 1].toInt() and 0xFF) != 0xBC) return "SSAD: cola distinta de BC"
        val ok = sha1(full.copyOfRange(1, n - 21), staticData).contentEquals(full.copyOfRange(n - 21, n - 1))
        return if (ok) "SDA VERIFICADA · DAC ${Hex.of(full.copyOfRange(3, 5))} · ${staticData.size} bytes autenticados"
        else "SDA NO VERIFICADA: el hash no cuadra sobre ${staticData.size} bytes (registros de la AFL alterados o incompletos)"
    }

    class IccPublicKey(val modulus: ByteArray, val exponent: ByteArray, val pan: String, val hashOk: Boolean) {
        val keyBits: Int get() = modulus.size * 8
    }

    /** ICC public key from 9F46 / 9F47 / 9F48, checked with the issuer key (Book 2 §6.4). */
    fun recoverIccPk(
        issuerModulus: ByteArray, issuerExponent: ByteArray,
        cert9F46: ByteArray, exp9F47: ByteArray, rem9F48: ByteArray, staticData: ByteArray,
    ): Pair<IccPublicKey?, String> {
        val full = recover(cert9F46, issuerExponent, issuerModulus)
            ?: return null to "Certificado del ICC no recuperable: ${cert9F46.size} bytes frente a una clave de ${issuerModulus.size}"
        val n = full.size
        if ((full[0].toInt() and 0xFF) != 0x6A) return null to "Certificado del ICC: cabecera distinta de 6A"
        if ((full[1].toInt() and 0xFF) != 0x04) return null to "Certificado del ICC: formato ${"%02X".format(full[1])} en vez de 04"
        if ((full[n - 1].toInt() and 0xFF) != 0xBC) return null to "Certificado del ICC: cola distinta de BC"
        val hashOk = sha1(full.copyOfRange(1, n - 21), rem9F48, exp9F47, staticData)
            .contentEquals(full.copyOfRange(n - 21, n - 1))
        val length = full[19].toInt() and 0xFF
        val leftmost = full.copyOfRange(21, n - 21)
        val modulus = if (length <= leftmost.size) leftmost.copyOfRange(0, length)
        else leftmost + rem9F48.copyOfRange(0, minOf(rem9F48.size, length - leftmost.size))
        val pan = Hex.of(full.copyOfRange(2, 12)).trimEnd('F')
        val key = IccPublicKey(modulus, exp9F47, pan, hashOk)
        val verdict = if (hashOk) "Certificado del ICC VÁLIDO · clave de la tarjeta ~${key.keyBits} bits · PAN ${mask(pan)}"
        else "Certificado del ICC INVÁLIDO: el hash no cuadra sobre ${staticData.size} bytes de datos estáticos"
        return key to verdict
    }

    /** PAN as it may be shown: BIN and last four. */
    fun mask(pan: String): String =
        if (pan.length < 10) "*".repeat(pan.length)
        else pan.take(6) + "*".repeat(pan.length - 10) + pan.takeLast(4)

    /**
     * Whole chain for one application: CA -> issuer -> (SSAD | ICC). Uses the built-in CAPK table
     * unless a key for the same RID and index was typed in CONFIGURACIÓN.
     */
    fun verifyChain(app: AppDump, tlvs: List<Tlv>, userCaKeys: List<Settings.CaKey>): List<String> {
        fun find(tag: String): ByteArray? = tlvs.firstNotNullOfOrNull { it.find(tag) }?.value
        val out = ArrayList<String>()
        val cert = find("90") ?: return listOf("La aplicación no entrega certificado del emisor (90): sin autenticación offline")
        val index = find("8F")?.let { Hex.of(it) } ?: return listOf("Certificado del emisor presente sin índice de CA (8F)")
        val exponent = find("9F32") ?: return listOf("Certificado del emisor presente sin exponente (9F32)")
        val rid = app.aid.take(10)
        val caKey = Capk.find(rid, index, userCaKeys)
            ?: return listOf("No hay clave CA $rid/$index, ni incluida ni en CONFIGURACIÓN (${Capk.countFor(rid)} incluidas para este RID)")
        val caModulus = Hex.bytesOrNull(caKey.modulusHex) ?: return listOf("La clave CA $rid/$index tiene un módulo inválido")
        val issuer = recoverIssuerPk(cert, exponent, caModulus, caKey.exponent, find("92") ?: ByteArray(0))
            ?: return listOf("Certificado del emisor no recuperable con la clave CA $rid/$index (tamaño no coincide)")
        out.add(
            (if (issuer.valid) "Clave del emisor RECUPERADA" else "Certificado del emisor INVÁLIDO") +
                " · CA $rid/$index ${caKey.label} · emisor ${issuer.issuerId} · caduca ${issuer.expiry} · ~${issuer.keyBits} bits"
        )
        if (!issuer.valid) {
            out.add("cabecera ${issuer.headerOk} · formato ${issuer.formatOk} · hash ${issuer.hashOk} · cola ${issuer.trailerOk}")
            return out
        }
        val static = staticData(app)
        if (static.isEmpty()) {
            out.add("La AFL no marcó ningún registro para autenticación: no hay datos estáticos que verificar")
            return out
        }
        find("93")?.let { out.add(verifySda(issuer.modulus, issuer.exponent, it, static)) }
        val iccCert = find("9F46")
        if (iccCert != null) {
            val iccExp = find("9F47")
            if (iccExp == null) out.add("Certificado del ICC presente sin exponente (9F47)")
            else out.add(recoverIccPk(issuer.modulus, issuer.exponent, iccCert, iccExp, find("9F48") ?: ByteArray(0), static).second)
            out.add("La firma dinámica (DDA/CDA) no se pide: INTERNAL AUTHENTICATE y GENERATE AC quedan fuera de esta app")
        }
        if (find("93") == null && iccCert == null) out.add("La tarjeta no ofrece ni 93 (SDA) ni 9F46 (DDA/CDA)")
        return out
    }
}
