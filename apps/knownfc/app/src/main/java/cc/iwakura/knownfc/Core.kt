package cc.iwakura.knownfc

/** The Rust core (apps/knownfc/core): knowNFC's decoders, shared with the desktop app. */
object Core {
    init {
        System.loadLibrary("knownfc_core")
    }

    /**
     * The card as the core reaches it. [transceive] is one APDU; [low] is everything underneath
     * it — MIFARE Classic authentication and block reads, ISO 14443-3 raw frames and ISO 15693
     * commands — which is what lets a tag that does not speak ISO-DEP be read at all.
     */
    interface Transceiver {
        /** `null` when the card stays silent. The core zeroes the returned array after copying it. */
        fun transceive(command: ByteArray): ByteArray?

        /**
         * One low-level exchange. [channel] matches `lowlevel::channel` in the core
         * (1 raw, 2 Classic auth, 3 Classic block read, 4 vicinity). `null` when the card
         * refuses or the reader offers nothing on that channel, which the core treats as an
         * answer rather than an error.
         */
        fun low(channel: Int, payload: ByteArray): ByteArray? = null
    }

    /**
     * Reads a knowNFC backup (or an nfcprobe FeliCa dump) and returns JSON:
     * `{"title", "complete", "sections": [{"title", "rows": [[label, value]]}]}` or `{"error"}`.
     */
    external fun describeBackup(path: String): String

    /**
     * Reads the contactless card the reader selected, saves the capture in [backupDir] and
     * returns the same JSON as [describeBackup] plus `"saved"` (path) or `"save_error"`.
     * Card numbers are truncated before anything is returned or saved. [sak] is -1 when unknown.
     */
    external fun readContactless(
        type: Int, uid: ByteArray, atqa: ByteArray?, sak: Int, ats: ByteArray?,
        transceiver: Transceiver, backupDir: String, deepDictionary: Boolean,
    ): String

    /** As [readContactless], for the chip in the contact slot, already powered. */
    external fun readContact(atr: ByteArray, transceiver: Transceiver, backupDir: String): String
}
