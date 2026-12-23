package cc.iwakura.knownfc

import java.io.File

/**
 * A made-up contact chip answered from Kotlin, to exercise the core's reading path (the JNI
 * callback, redaction and saving) on the device without the reader. The number is the public
 * test number 4111 1111 1111 1111; nothing here comes from a real card.
 */
object SelfTest {
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun tlv(tag: String, value: ByteArray) = hex(tag) + byteArrayOf(value.size.toByte()) + value

    private val OK = hex("9000")
    private val VISA = hex("A0000000031010")

    /** Runs the read and returns the core's JSON. [handedOver] collects each answer array given to the core. */
    fun readSyntheticChip(directory: File, handedOver: MutableList<ByteArray>): String {
        val selectVisa = hex("00A4040007") + VISA + byteArrayOf(0)
        val record = tlv("70", tlv("5A", hex("4111111111111111")) + tlv("5F24", hex("301231")))
        val chip = object : Core.Transceiver {
            override fun transceive(command: ByteArray): ByteArray {
                val answer = when {
                    command.contentEquals(selectVisa) ->
                        tlv("6F", tlv("84", VISA) + tlv("A5", tlv("50", "TARJETA SINTETICA".toByteArray()))) + OK
                    command.contentEquals(hex("00B2010C00")) -> record + OK
                    else -> hex("6A82")
                }
                handedOver += answer // the same array the core receives, to check it comes back zeroed
                return answer
            }
        }
        return Core.readContact(hex("3B6800000073C84013009000"), chip, directory.absolutePath)
    }
}
