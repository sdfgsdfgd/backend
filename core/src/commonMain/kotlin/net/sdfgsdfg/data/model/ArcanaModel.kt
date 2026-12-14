package net.sdfgsdfg.data.model

enum class ArcanaTransport { RPC, API }

enum class ArcanaModelFamily(
    val selector: String,
    val label: String,
    val transport: ArcanaTransport,
) {
    LATEST("latest", "Latest", ArcanaTransport.RPC),
    GPT_62("6.2", "GPT-6.2", ArcanaTransport.RPC),
    GPT_6("6", "GPT-6", ArcanaTransport.RPC),
    GPT_56("5.6", "GPT-5.6", ArcanaTransport.RPC),
    DEEPSEEK_WEB("deepseek-web", "DeepSeek Web", ArcanaTransport.RPC),
    DEEPSEEK_FLASH("deepseek-flash", "DeepSeek Flash", ArcanaTransport.API),
    DEEPSEEK_PRO("deepseek-v4-pro", "DeepSeek V4 Pro", ArcanaTransport.API),
}

class ArcanaModelOption private constructor(
    val family: ArcanaModelFamily,
    val wire: String,
    val effortLabel: String? = null,
    val apiEffort: String? = null,
) {
    val cliModel = if (apiEffort != null) family.selector else wire
    val label = effortLabel?.let { "${family.label} · $it" } ?: family.label
    val pacingProvider = when (family.transport) {
        ArcanaTransport.API -> null
        ArcanaTransport.RPC -> if (family == ArcanaModelFamily.DEEPSEEK_WEB) "deepseek" else "chatgpt"
    }

    companion object {
        // RPC choices mirror server_py/_4_models.py MODEL_CAPABILITIES.
        val byFamily: Map<ArcanaModelFamily, List<ArcanaModelOption>> = ArcanaModelFamily.entries.associateWith { family ->
            when {
                family.transport == ArcanaTransport.API -> listOf("off", "low", "high", "max").map { effort ->
                    ArcanaModelOption(family, "${family.selector}:$effort", effort.replaceFirstChar(Char::uppercaseChar), effort)
                }
                family == ArcanaModelFamily.DEEPSEEK_WEB -> listOf(ArcanaModelOption(family, family.selector))
                else -> buildList {
                    add(ArcanaModelOption(family, "${family.selector}-instant", "Instant"))
                    add(ArcanaModelOption(family, "${family.selector}-thinking-standard", "Medium"))
                    add(ArcanaModelOption(family, "${family.selector}-thinking-extended", "High"))
                    add(ArcanaModelOption(family, "${family.selector}-thinking-heavy", "Extra High"))
                    if (family != ArcanaModelFamily.GPT_62) add(ArcanaModelOption(family, "${family.selector}-pro", "Pro"))
                }
            }
        }
        private val byWire = byFamily.values.flatten().associateBy(ArcanaModelOption::wire)
        val default: ArcanaModelOption = byWire.getValue("latest-pro")

        fun fromWire(value: String?): ArcanaModelOption? = when (value) {
            "deepseek", "deepseek-expert", "deepseek-instant" -> byWire["deepseek-flash:high"]
            else -> value?.let(byWire::get)
        }
    }
}
