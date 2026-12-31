package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.Carrier
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.Rat
import dev.qcom.bandmenu.network.ServiceMode
import dev.qcom.bandmenu.network.nrBandLabelForArfcn
import org.json.JSONArray
import org.json.JSONObject

/*
 * Carrier aggregation helpers for the Bands page. The network decides which
 * carriers it adds; a phone can only allow or forbid them. So a preset opens
 * everything one kind of aggregation needs, [aggregationLimits] names the
 * settings that would prevent it, and the speed finder (SpeedFinder.kt)
 * measures which preset is fastest here. Pure and device-free.
 */

/** What to open the modem up for. */
enum class AggregationPreset {
    /** Every band, SA and NSA: the network picks. */
    AUTO,
    /** EN-DC: an LTE anchor with its SCells, plus an NR leg with its own. */
    LTE_NR,
    /** Standalone NR with NR CA. */
    NR,
    /** LTE CA without NR. */
    LTE,
    /** As [LTE_NR] and [LTE], without LTE's narrow bands below 1 GHz: indoors the
     *  phone often picks one as its primary, with wider ones in reach. */
    LTE_NR_MID,
    LTE_MID;

    val skipsLowBands get() = this == LTE_NR_MID || this == LTE_MID
}

/** LTE bands below 1 GHz: far-reaching, but 5 to 10 MHz wide as a rule. */
val LOW_LTE_BANDS = setOf(5, 6, 8, 12, 13, 14, 17, 18, 19, 20, 26, 27, 28, 29, 31, 44, 67, 68, 71, 72, 73, 85, 87, 88, 103, 106)

/**
 * The state [preset] applies on top of [current], from the [bands] the page
 * shows. GSM and WCDMA stay as they are, and no preset takes LTE away:
 * without it, calls fail wherever the operator has no voice over NR.
 * With one NR mask for SA and NSA ([independentNr] false) both lists are set.
 */
fun presetState(preset: AggregationPreset, current: SimState, bands: SimBandFilter, independentNr: Boolean): SimState {
    val rats = (if (preset == AggregationPreset.LTE || preset == AggregationPreset.LTE_MID) current.ratMask - RatType.NR else current.ratMask + RatType.NR) + RatType.LTE
    val base = current.copy(ratMask = rats, lteBands = if (preset.skipsLowBands) bands.lte - LOW_LTE_BANDS else bands.lte)
    val nsa = if (independentNr) bands.nrNsa else bands.nrNsa + bands.nrSa
    val sa = if (independentNr) bands.nrSa else nsa
    val oneMask = !independentNr
    return when (preset) {
        AggregationPreset.AUTO -> base.copy(nrMode = NrMode.BOTH, nrNsaBands = nsa, nrSaBands = sa)
        AggregationPreset.LTE_NR, AggregationPreset.LTE_NR_MID -> base.copy(nrMode = NrMode.NSA, nrNsaBands = nsa, nrSaBands = if (oneMask) sa else base.nrSaBands)
        AggregationPreset.NR -> base.copy(nrMode = NrMode.SA, nrSaBands = sa, nrNsaBands = if (oneMask) nsa else base.nrNsaBands)
        AggregationPreset.LTE, AggregationPreset.LTE_MID -> base
    }
}

/**
 * The presets that make sense with [bands]: the NR ones need NR hardware, the
 * ones without low bands need both kinds, or they'd change nothing or leave none.
 */
fun availablePresets(hardware: HardwareBands, bands: SimBandFilter): List<AggregationPreset> {
    val mid = (hardware.lte intersect bands.lte) - LOW_LTE_BANDS
    val low = (hardware.lte intersect bands.lte) intersect LOW_LTE_BANDS
    return AggregationPreset.entries.filter { p ->
        (hardware.nr.isNotEmpty() || p == AggregationPreset.AUTO || p == AggregationPreset.LTE || p == AggregationPreset.LTE_MID) &&
            (!p.skipsLowBands || (mid.isNotEmpty() && low.isNotEmpty()))
    }
}

/** A setting that keeps the modem from aggregating all it could. */
enum class AggregationLimit { NO_LTE, NO_NR, SA_ONLY, NO_NSA_BANDS, ONE_LTE_BAND, ONE_NR_BAND, LTE_CELL_LOCK, NR_CELL_LOCK }

/** What in [state] and the cell locks holds aggregation back, most limiting first. */
fun aggregationLimits(
    state: SimState,
    locks: CellLockState,
    hardware: HardwareBands,
    earfcnOnlyLock: Boolean = false
): List<AggregationLimit> = buildList {
    // An unread state (no RAT at all) says nothing.
    if (state.ratMask.isEmpty()) return@buildList
    val lte = RatType.LTE in state.ratMask && state.lteBands.isNotEmpty()
    val nrBands = when (state.nrMode) {
        NrMode.SA -> state.nrSaBands
        NrMode.NSA -> state.nrNsaBands
        else -> state.nrSaBands + state.nrNsaBands
    }
    val nr = RatType.NR in state.ratMask && nrBands.isNotEmpty()
    if (!lte) add(AggregationLimit.NO_LTE)
    if (hardware.nr.isNotEmpty()) {
        if (!nr) add(AggregationLimit.NO_NR)
        else if (state.nrMode == NrMode.SA) add(AggregationLimit.SA_ONLY)
        else if (state.nrNsaBands.isEmpty()) add(AggregationLimit.NO_NSA_BANDS)
        if (nr && nrBands.size == 1) add(AggregationLimit.ONE_NR_BAND)
    }
    if (lte && state.lteBands.size == 1) add(AggregationLimit.ONE_LTE_BAND)
    if (locks.nr.active) add(AggregationLimit.NR_CELL_LOCK)
    if (earfcnOnlyLock || (locks.lte.valid && locks.lte.locks.isNotEmpty())) add(AggregationLimit.LTE_CELL_LOCK)
}

/** The carriers in use, e.g. 3 carriers, 135 MHz, "B3 + B1 + n78". */
data class Aggregate(
    val carriers: Int,
    /** Sum of the known downlink bandwidths. */
    val mhz: Double,
    /** False when a carrier's bandwidth isn't known (NR SCells without DIAG). */
    val complete: Boolean,
    val bands: String,
    /** Carriers set up but idle just now, "B3 + B1": the network switches them on with traffic. */
    val ready: String = ""
)

/**
 * What [s] has aggregated, or null without LTE or NR service. An LTE SCell
 * that is configured but not activated carries no data, so it isn't counted.
 */
fun aggregateOf(s: NetworkSnapshot): Aggregate? {
    val all: List<Pair<String?, Double?>> = when (s.mode) {
        ServiceMode.LTE -> s.carrierGroups.firstOrNull()?.carriers.orEmpty().filter(::inUse).map { it.band to it.bandwidthMhz }
        ServiceMode.NR_NSA -> s.endc?.carriers.orEmpty().filter(::inUse).map { bandName(it) to it.bandwidthMhz }
        ServiceMode.NR_SA -> {
            val group = s.carrierGroups.firstOrNull()
            val listed = group?.carriers.orEmpty().map { (bandName(it) ?: it.role) to it.bandwidthMhz }
            // Without DIAG the group lists only the SCells; the PCell is in its card.
            if (group?.nrTable == true) listed else {
                val card = s.cells.firstOrNull { it.rat == Rat.NR }
                fun field(label: String) = card?.fields?.firstOrNull { it.label == label }?.value?.takeIf { it != "–" }
                // "100 MHz", or "70(50) MHz" with a narrower active BWP.
                val mhz = field("Bandwidth")?.substringBefore(' ')?.substringBefore('(')?.toDoubleOrNull()
                (if (card != null) listOf(field("Band") to mhz) else emptyList()) + listed
            }
        }
        else -> emptyList()
    }
    if (all.isEmpty()) return null
    val idle = when (s.mode) {
        ServiceMode.LTE -> s.carrierGroups.firstOrNull()?.carriers.orEmpty()
        ServiceMode.NR_NSA -> s.endc?.carriers.orEmpty()
        else -> emptyList()
    }.filterNot(::inUse).mapNotNull(::bandName).joinToString(" + ")
    return Aggregate(
        ready = idle,
        carriers = all.size,
        mhz = all.sumOf { it.second ?: 0.0 },
        complete = all.all { it.second != null },
        bands = all.joinToString(" + ") { (band, _) -> band?.takeIf { it != "–" } ?: "?" }
    )
}

/**
 * A carrier's band; an NR one the modem hasn't named gets both bands its
 * frequency lies in, "n77/78" (3.5 GHz), rather than nothing.
 */
private fun bandName(c: Carrier): String? = c.band?.takeIf { it != "–" && it != "n?" }
    ?: if (c.nr != null || c.role == "SCG" || c.band != null)
        nrBandLabelForArfcn(c.channel.substringBefore(' ').toLongOrNull() ?: 0L) else null

/** Switched on, or with data in the last window: DIAG gives the state of one
 *  moment, and a secondary goes off and on many times during a download. */
internal fun inUse(c: Carrier) = c.state != "Configured" || (c.diag?.transportBlocks ?: 0) > 0

/**
 * The daemon commands that take the modem from [current] to [target], in the
 * order they must be sent. Used by the Bands page's Apply and by the finder.
 *
 * The RAT goes first: on some phones (Galaxy S25 Edge) a RAT write resets the
 * band preferences to all bands, so the band writes must follow it. Every
 * write is sent only when it differs from the modem's state, so changing the
 * NR bands doesn't rewrite the LTE or WCDMA masks. A modem state that can't be
 * read (null or no RAT) counts as "all changed", and so does a RAT write.
 */
fun bandCommands(
    target: SimState,
    current: SimState?,
    hasNrHardware: Boolean,
    independentNr: Boolean,
    /** From [nrModeCommand]; separate so the caller can tell its rejection apart. */
    modeCommand: JSONObject?
): List<JSONObject> = buildList {
    val now = current?.takeIf { it.ratMask.isNotEmpty() }
    val ratChanged = target.ratMask != now?.ratMask
    if (ratChanged) add(JsonRequestBuilder.ratSet(target.ratMask))
    // Null = send every mask.
    val was = now.takeIf { !ratChanged }
    if (target.gsmBands != was?.gsmBands) add(JsonRequestBuilder.gsmSet(target.gsmBands))
    if (target.wcdmaBands != was?.wcdmaBands) add(JsonRequestBuilder.wcdmaSet(target.wcdmaBands))
    if (target.lteBands != was?.lteBands) add(JsonRequestBuilder.lteSet(target.lteBands))
    if (hasNrHardware) {
        if (independentNr) {
            if (target.nrNsaBands != was?.nrNsaBands) add(JsonRequestBuilder.nrNsaSet(target.nrNsaBands))
            if (target.nrSaBands != was?.nrSaBands) add(JsonRequestBuilder.nrSaSet(target.nrSaBands))
        } else if (target.nrNsaBands != was?.nrNsaBands) {
            add(JsonRequestBuilder.nrSet(target.nrNsaBands))
        }
        modeCommand?.let { add(it) }
    }
    if (target.usageMode != UsageMode.UNKNOWN && target.usageMode != now?.usageMode)
        add(JsonRequestBuilder.usagePrefSet(target.usageMode))
}

/** The NR mode only when it changes, so a modem that can't set it (the X55)
 *  doesn't fail every Apply. */
fun nrModeCommand(target: SimState, current: SimState?, hasNrHardware: Boolean, settable: Boolean): JSONObject? =
    if (hasNrHardware && settable && target.nrMode != NrMode.UNKNOWN && target.nrMode != current?.nrMode)
        JsonRequestBuilder.modeSet(target.nrMode) else null

/** [SimState] as text, so a finder run that was cut short can be undone later. */
object SimStateCodec {
    fun encode(s: SimState): String = JSONObject()
        .put("rat", JSONArray(s.ratMask.map { it.name }))
        .put("gsm", JSONArray(s.gsmBands.sorted()))
        .put("wcdma", JSONArray(s.wcdmaBands.sorted()))
        .put("lte", JSONArray(s.lteBands.sorted()))
        .put("nsa", JSONArray(s.nrNsaBands.sorted()))
        .put("sa", JSONArray(s.nrSaBands.sorted()))
        .put("mode", s.nrMode.name)
        .put("usage", s.usageMode.name)
        .toString()

    fun decode(text: String): SimState? = runCatching {
        val o = JSONObject(text)
        fun ints(k: String) = o.getJSONArray(k).let { a -> (0 until a.length()).map(a::getInt).toSet() }
        SimState(
            ratMask = o.getJSONArray("rat").let { a -> (0 until a.length()).map { RatType.valueOf(a.getString(it)) }.toSet() },
            gsmBands = ints("gsm"), wcdmaBands = ints("wcdma"), lteBands = ints("lte"),
            nrNsaBands = ints("nsa"), nrSaBands = ints("sa"),
            nrMode = NrMode.valueOf(o.getString("mode")),
            usageMode = UsageMode.valueOf(o.getString("usage"))
        )
    }.getOrNull()?.takeIf { it.ratMask.isNotEmpty() }
}
