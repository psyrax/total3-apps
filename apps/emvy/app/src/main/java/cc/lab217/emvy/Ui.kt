package cc.lab217.emvy

/** Lab217 house palette: near black, cream text, one orange accent, hard edges. */
object Pal {
    const val VOID = 0xFF0B0B0B.toInt()
    const val PANEL = 0xFF171617.toInt()
    const val RAISED = 0xFF201F21.toInt()
    const val LINE = 0xFF312F33.toInt()
    const val LINE_DIM = 0xFF232224.toInt()
    const val TEXT = 0xFFF4DECD.toInt()
    const val MUTED = 0xFFB8A999.toInt()
    const val FAINT = 0xFF6F6459.toInt()
    const val ACCENT = 0xFFFF8A3C.toInt()
    const val ACCENT_DIM = 0xFF9A5A2A.toInt()
    const val DANGER = 0xFFD8584A.toInt()
}

enum class Weight { REGULAR, SEMIBOLD, BOLD, MONO }
