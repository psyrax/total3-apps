package cc.lab217.emvy

/**
 * Terminal profile sweep: reads the same application several times, each with a different
 * terminal profile, and reports what changed.
 *
 * A card answers the GPO with what the terminal claims to be. Tell it you have no PIN pad and
 * the CVM list often changes; raise the amount over the contactless CVM limit and it may ask
 * for a cardholder check; claim a different TTQ and the AFL itself can grow. The default
 * profile sees one of those worlds, and only one.
 *
 * Every profile here sends the same commands a normal read sends. No new APDU, nothing from
 * the PED: the depth comes from asking the same question in different ways.
 */
object Sweep {

    class Profile(val name: String, val why: String, val overrides: Map<String, ByteArray>)

    class Pass(
        val profile: Profile,
        val ok: Boolean,
        val error: String? = null,
        val aip: String? = null,
        val afl: String? = null,
        val records: Int = 0,
        val tags: Set<String> = emptySet(),
        val cvm: List<String> = emptyList(),
        val app: Emv.Application? = null,
    )

    class Result(val aid: String, val passes: List<Pass>) {
        /** Tags that only some profiles revealed: the point of the whole exercise. */
        val exclusiveTags: Map<String, List<String>> by lazy {
            val ok = passes.filter { it.ok }
            if (ok.size < 2) emptyMap() else {
                val common = ok.map { it.tags }.reduce { a, b -> a intersect b }
                ok.associate { it.profile.name to (it.tags - common).sorted() }.filterValues { it.isNotEmpty() }
            }
        }
        val differs: Boolean
            get() = passes.filter { it.ok }.map { "${it.aip}|${it.afl}|${it.cvm}" }.distinct().size > 1
    }

    /** Hex override that falls back to leaving the default when the text is malformed. */
    private fun over(vararg pairs: Pair<String, String>): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        for ((tag, hex) in pairs) Hex.bytesOrNull(hex)?.let { out[tag] = it }
        return out
    }

    /**
     * The profiles worth trying, in order. Each one is a plausible terminal, not a random
     * mutation: that is what makes a difference meaningful instead of noise.
     */
    fun profiles(aid: String): List<Profile> {
        val acquirer = AidParams.profileFor(aid)
        val list = ArrayList<Profile>()
        list += Profile("Por defecto", "el perfil de la app, tal cual", emptyMap())
        if (acquirer.isNotEmpty()) {
            list += Profile("Adquirente", "capacidades y TTQ como los configura Clip para este AID", acquirer)
        }
        list += Profile(
            "Sin PIN pad",
            "terminal que no puede pedir NIP: suele cambiar la lista CVM",
            over("9F33" to "E028C8", "9F40" to "0000000000"),
        )
        list += Profile(
            "Solo banda",
            "capacidades de terminal sin chip: busca degradación a banda magnética",
            over("9F33" to "2028C8", "9F35" to "22"),
        )
        list += Profile(
            "Desatendido",
            "cajero/vending (terminal type 24): CVM y límites distintos",
            over("9F35" to "24", "9F33" to "E0B8C8"),
        )
        list += Profile(
            "Monto alto",
            "por encima del límite CVM sin contacto: debería exigir verificación",
            over("9F02" to "000005000000"),
        )
        list += Profile(
            "Moneda extranjera",
            "USD sobre terminal MX: activa reglas de país y conversión",
            over("5F2A" to "0840", "9F1A" to "0484"),
        )
        list += Profile(
            "TTQ sin CVM en línea",
            "contactless que no soporta CVM en línea ni CDA",
            over("9F66" to "26000000"),
        )
        list += Profile(
            "TTQ completo",
            "contactless con todas las capacidades anunciadas",
            over("9F66" to "F6204000"),
        )
        return list
    }

    private fun snapshot(profile: Profile, app: Emv.Application): Pass {
        val tlvs = app.records.flatMap { it.tlvs } + (app.gpoTlvs ?: emptyList()) + (app.fci ?: emptyList())
        val tags = LinkedHashSet<String>()
        fun walk(list: List<Tlv>) {
            for (t in list) {
                tags.add(t.tag.uppercase())
                walk(t.children)
            }
        }
        walk(tlvs)
        app.dataObjects.keys.forEach { tags.add(it.uppercase()) }
        val cvmBytes = tlvs.firstNotNullOfOrNull { it.find("8E") }?.value
        val cvm = cvmBytes?.let { Cvm.parseList(it)?.rules?.map { r -> "${r.codeName} [${r.conditionName}]" } } ?: emptyList()
        return Pass(
            profile = profile,
            ok = true,
            aip = app.aip?.let { Hex.of(it) },
            afl = app.afl?.let { Hex.of(it) },
            records = app.records.size,
            tags = tags,
            cvm = cvm,
            app = app,
        )
    }

    /**
     * Runs the sweep over one AID. [read] performs one exploration with the given profile; the
     * caller supplies it so this object stays free of the transport.
     */
    fun run(
        aid: String,
        base: Map<String, ByteArray>,
        read: (Map<String, ByteArray>) -> Emv.Application?,
        onStep: (String) -> Unit = {},
    ): Result {
        val passes = ArrayList<Pass>()
        for (profile in profiles(aid)) {
            onStep(profile.name)
            val merged = LinkedHashMap(base)
            merged.putAll(profile.overrides)
            val pass = try {
                val app = read(merged)
                if (app == null) Pass(profile, false, "la tarjeta no respondió al GPO")
                else snapshot(profile, app)
            } catch (e: Throwable) {
                Pass(profile, false, (e.javaClass.simpleName + ": " + (e.message ?: "")).trim())
            }
            passes.add(pass)
        }
        return Result(aid, passes)
    }

    /** Human report, ready for the card view. */
    fun report(result: Result): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val ok = result.passes.count { it.ok }
        out.add(
            "Perfiles probados" to "$ok de ${result.passes.size} contestaron" +
                if (result.differs) " · la tarjeta responde DISTINTO según el terminal" else " · misma respuesta en todos"
        )
        for (pass in result.passes) {
            val body = if (!pass.ok) "sin respuesta: ${pass.error}" else buildString {
                append("AIP ").append(pass.aip ?: "-").append(" · AFL ").append(pass.afl ?: "-").append('\n')
                append(pass.records).append(" registros · ").append(pass.tags.size).append(" tags\n")
                append(if (pass.cvm.isEmpty()) "sin lista CVM" else "CVM: " + pass.cvm.joinToString(" | "))
            }
            out.add("${pass.profile.name} — ${pass.profile.why}" to body)
        }
        val exclusive = result.exclusiveTags
        if (exclusive.isNotEmpty()) {
            out.add(
                "Tags que sólo aparecen con cierto perfil" to
                    exclusive.entries.joinToString("\n") { (name, tags) -> "$name: ${tags.joinToString(" ")}" }
            )
        }
        return out
    }
}
