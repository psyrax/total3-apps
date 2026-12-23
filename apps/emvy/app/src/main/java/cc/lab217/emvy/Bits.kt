package cc.lab217.emvy

/** EMV bit fields (AIP, AUC, TTQ), ported from EMVy's `emvy/core/emvbits.py`. */
object Bits {
    class Flag(val name: String, val set: Boolean)

    private class Spec(val byte: Int, val bit: Int, val name: String)

    private fun decode(data: ByteArray, spec: List<Spec>): List<Flag> = spec.map { s ->
        val isSet = if (s.byte < data.size) {
            val mask = 1 shl (s.bit - 1)
            ((data[s.byte].toInt() and 0xFF) and mask) != 0
        } else false
        Flag(s.name, isSet)
    }

    fun setFlags(flags: List<Flag>): List<String> = flags.filter { it.set }.map { it.name }

    private val AIP = listOf(
        Spec(0, 7, "SDA soportado"),
        Spec(0, 6, "DDA soportado"),
        Spec(0, 5, "Verificación de titular (CVM) soportada"),
        Spec(0, 4, "Gestión de riesgo del terminal requerida"),
        Spec(0, 3, "Autenticación del emisor soportada"),
        Spec(0, 2, "CVM en el dispositivo (CDCVM) soportado"),
        Spec(0, 1, "CDA soportado"),
        Spec(1, 8, "Modo EMV (contactless) soportado"),
        Spec(1, 1, "Protocolo anti-relay (RRP) soportado"),
    )

    fun decodeAip(data: ByteArray): List<Flag> = decode(data, AIP)

    private val AUC = listOf(
        Spec(0, 8, "Válida para efectivo doméstico"),
        Spec(0, 7, "Válida para efectivo internacional"),
        Spec(0, 6, "Válida para bienes domésticos"),
        Spec(0, 5, "Válida para bienes internacionales"),
        Spec(0, 4, "Válida para servicios domésticos"),
        Spec(0, 3, "Válida para servicios internacionales"),
        Spec(0, 2, "Válida en cajeros (ATM)"),
        Spec(0, 1, "Válida en terminales no-ATM"),
        Spec(1, 8, "Cashback doméstico permitido"),
        Spec(1, 7, "Cashback internacional permitido"),
    )

    fun decodeAuc(data: ByteArray): List<Flag> = decode(data, AUC)

    private val TTQ = listOf(
        Spec(0, 8, "MSD soportado"),
        Spec(0, 6, "EMV modo soportado"),
        Spec(0, 5, "EMV por contacto soportado"),
        Spec(0, 4, "Lector solo-offline"),
        Spec(0, 3, "PIN online soportado"),
        Spec(0, 2, "Firma soportada"),
        Spec(0, 1, "ODA para autorización online soportada"),
        Spec(1, 8, "Criptograma online requerido"),
        Spec(1, 7, "CVM requerido"),
        Spec(1, 6, "PIN offline por contacto soportado"),
        Spec(2, 8, "Issuer Update Processing soportado"),
        Spec(2, 7, "CDCVM (Consumer Device CVM) soportado"),
    )

    fun decodeTtq(data: ByteArray): List<Flag> = decode(data, TTQ)
}
