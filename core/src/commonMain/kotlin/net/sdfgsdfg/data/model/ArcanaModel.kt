package net.sdfgsdfg.data.model

import net.sdfgsdfg.data.model.ArcanaRpcEffort.*

enum class ArcanaTransport { RPC, API }

internal enum class ArcanaRpcEffort(val suffix: String, val label: String) {
    DIRECT("direct", "Direct"),
    INSTANT("instant", "Instant"),
    LIGHT("thinking-light", "Light"),
    MEDIUM("thinking-standard", "Medium"),
    HIGH("thinking-extended", "High"),
    EXTRA_HIGH("thinking-heavy", "Extra High"),
    MAX("thinking-max", "Max"),
    PRO("pro", "Pro"),
    ASTRA_LIGHT("thinking-astra-light", "Astra Light"),
    ASTRA_MEDIUM("thinking-astra-medium", "Astra Medium"),
}

private val sixPower = listOf(LIGHT, MEDIUM, HIGH, EXTRA_HIGH, MAX, PRO)
private val fivePower = sixPower.dropLast(1)

enum class ArcanaModelFamily(
    val selector: String,
    val label: String,
    val transport: ArcanaTransport,
    internal val rpcEfforts: List<ArcanaRpcEffort> = emptyList(),
) {
    LATEST("latest", "Latest", ArcanaTransport.RPC, listOf(
        INSTANT, MEDIUM, HIGH, EXTRA_HIGH, ASTRA_LIGHT, ASTRA_MEDIUM, PRO,
    )),
    GPT_63("6.3", "GPT-6.3 Astra", ArcanaTransport.RPC, sixPower),
    GPT_62("6.2", "GPT-6.2", ArcanaTransport.RPC, listOf(INSTANT, MEDIUM, HIGH, EXTRA_HIGH, MAX, PRO)),
    GPT_61("6.1", "GPT-6.1 Terra", ArcanaTransport.RPC, sixPower),
    GPT_6_LUNA("6-luna", "GPT-6 Luna", ArcanaTransport.RPC, fivePower),
    GPT_62_ASTRA("6.2-astra", "GPT-6.2 Astra", ArcanaTransport.RPC, sixPower),
    GPT_62_SOL_WORK("6.2-sol-work", "GPT-6.2 Sol Work", ArcanaTransport.RPC, sixPower),
    GPT_61_SOL("6.1-sol", "GPT-6.1 Sol", ArcanaTransport.RPC, sixPower),
    GPT_6_ASTRA("6-astra", "GPT-6 Astra", ArcanaTransport.RPC, sixPower),
    GPT_6_SOL("6-sol", "GPT-6 Sol", ArcanaTransport.RPC, sixPower),
    GPT_6("6", "GPT-6", ArcanaTransport.RPC, listOf(
        INSTANT, MEDIUM, HIGH, EXTRA_HIGH, PRO,
    )),
    GPT_56_LUNA("5.6-luna", "GPT-5.6 Luna", ArcanaTransport.RPC, listOf(DIRECT) + fivePower),
    DEEPSEEK_FLASH("deepseek-flash", "DeepSeek Flash", ArcanaTransport.API),
    DEEPSEEK_PRO("deepseek-v4-pro", "DeepSeek V4 Pro", ArcanaTransport.API),
}

class ArcanaModelOption private constructor(
    val family: ArcanaModelFamily,
    val wire: String,
    val effortLabel: String,
    val apiEffort: String? = null,
) {
    val cliModel = if (apiEffort != null) family.selector else wire
    val label = "${family.label} · $effortLabel"
    val pacingProvider = if (family.transport == ArcanaTransport.RPC) "chatgpt" else null
    val supportsAttachments = family.transport == ArcanaTransport.RPC || family == ArcanaModelFamily.DEEPSEEK_FLASH

    companion object {
        const val MAX_ATTACHMENTS = 6
        const val MAX_ATTACHMENT_BYTES = 6 * 1024 * 1024
        // This is the wire vocabulary for both Chat layouts, including saved and historic selections.
        private val byFamily: Map<ArcanaModelFamily, List<ArcanaModelOption>> = ArcanaModelFamily.entries.associateWith { family ->
            when (family.transport) {
                ArcanaTransport.API -> listOf("off", "low", "high", "max").map { effort ->
                    ArcanaModelOption(family, "${family.selector}:$effort", effort.replaceFirstChar(Char::uppercaseChar), effort)
                }
                ArcanaTransport.RPC -> family.rpcEfforts.map { effort ->
                    ArcanaModelOption(family, "${family.selector}-${effort.suffix}", effort.label)
                }
            }
        }
        private val byWire = byFamily.values.flatten().associateBy(ArcanaModelOption::wire)
        val default: ArcanaModelOption = byWire.getValue("latest-instant")

        // Match only exact successful selector cases from server_py. A bare Luna row has no Power slider.
        private val byCase = buildMap<String, ArcanaModelOption> {
            for (option in byWire.values.filter { it.family.transport == ArcanaTransport.RPC }) {
                val suffix = if (option.effortLabel == DIRECT.label) "" else " / ${option.effortLabel}"
                put(option.family.label + suffix, option)
                when (option.family) {
                    ArcanaModelFamily.LATEST -> put("Default" + suffix, option)
                    ArcanaModelFamily.GPT_62 -> put("GPT-6.2 Sol" + suffix, option)
                    else -> Unit
                }
            }
        }

        fun available(passed: List<String>): Map<ArcanaModelFamily, List<ArcanaModelOption>> {
            val rpc = passed.mapNotNull(byCase::get).distinct().ifEmpty { listOf(default) }
            return (rpc + byWire.values.filter { it.apiEffort != null }).groupBy { it.family }
        }

        fun fromWire(value: String?): ArcanaModelOption? = when (value) {
            "deepseek", "deepseek-expert", "deepseek-instant" -> byWire["deepseek-flash:high"]
            else -> value?.let(byWire::get)
        }
    }
}
