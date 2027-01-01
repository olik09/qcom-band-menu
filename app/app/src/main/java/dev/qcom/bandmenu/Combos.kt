package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.Carrier
import dev.qcom.bandmenu.network.MetricKind
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.Rat
import dev.qcom.bandmenu.network.ServiceMode
import dev.qcom.bandmenu.network.lteBandForEarfcn
import dev.qcom.bandmenu.network.nrBandsForArfcn

/*
 * Band combinations: which there are to try from the bands a scan found, what
 * each sets in the modem, and what a reading says is really in use. The phone
 * controls which bands are allowed and, with an LTE cell lock, which cell is
 * the primary; which of the allowed bands are then added is the network's
 * choice, so every result carries what was used, not only what was asked.
 */

/** An LTE cell the phone can hear, the strongest of its band. */
data class LteCell(val band: Int, val earfcn: Int, val pci: Int, val rsrp: Double?)

/**
 * Bands to allow. [nr] empty = LTE only. [sa] = NR on its own, [lte] unused.
 * [main] = the LTE cell to lock as the primary; null leaves it to the phone.
 */
data class Combo(val lte: Set<Int>, val nr: Set<Int> = emptySet(), val sa: Boolean = false, val main: LteCell? = null) {
    val size get() = (if (sa) 0 else lte.size) + nr.size

    /** "B1 + B3 + n40". */
    val label: String
        get() = ((if (sa) emptyList() else lte.sorted().map { "B$it" }) + nr.sorted().map { "n$it" }).joinToString(" + ")
}

/** Every non-empty choice from [items], smaller ones first. */
internal fun <T> subsets(items: List<T>): List<Set<T>> =
    (1 until (1 shl items.size)).map { mask -> items.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet() }.sortedBy { it.size }

/** More bands than this on one side would mean thousands of tests. */
private const val MAX_BANDS = 8

/**
 * Everything to test. First all bands at once, left to the phone and then with
 * each of [mains] made the primary in turn with 5G (cells of the same band
 * differ too: one site gave B28 + n40, its neighbour B28 + B3 + B3 + n40), and
 * without 5G each band's strongest; then every smaller choice of LTE bands with every choice of NR
 * bands, LTE alone, and NR alone where the network offers it ([nrSa]).
 */
fun allCombos(cells: List<LteCell>, nrNsa: Set<Int>, nrSa: Set<Int>, mains: List<LteCell> = cells): List<Combo> {
    val byBand = cells.sortedBy { it.band }.take(MAX_BANDS)
    val lte = subsets(byBand.map { it.band }).reversed()
    val nr = subsets(nrNsa.sorted().take(MAX_BANDS)).reversed()
    return buildList {
        for (n in nr.take(1) + listOf(emptySet())) {
            if (byBand.size > 1) {
                add(Combo(lte.first(), n))
                val allowed = if (n.isEmpty()) byBand else mains.filter { it.band in lte.first() }.sortedBy { it.band }
                allowed.forEach { add(Combo(lte.first(), n, main = it)) }
            }
        }
        for (n in nr + listOf(emptySet())) lte.forEach { add(Combo(it, n)) }
        subsets(nrSa.sorted().take(MAX_BANDS)).reversed().forEach { add(Combo(emptySet(), it, sa = true)) }
    }.distinct()
}

/** What [combo] applies on top of [current]. GSM, WCDMA and the usage setting stay. */
fun comboState(combo: Combo, current: SimState, independentNr: Boolean): SimState {
    val rats = current.ratMask + RatType.LTE
    return when {
        // LTE stays allowed on the bands it has: calls need it where there's no voice over NR.
        combo.sa -> current.copy(
            ratMask = rats + RatType.NR, nrMode = NrMode.SA, nrSaBands = combo.nr,
            nrNsaBands = if (independentNr) current.nrNsaBands else combo.nr
        )
        combo.nr.isEmpty() -> current.copy(ratMask = rats - RatType.NR, lteBands = combo.lte)
        else -> current.copy(
            ratMask = rats + RatType.NR, nrMode = NrMode.NSA, lteBands = combo.lte, nrNsaBands = combo.nr,
            nrSaBands = if (independentNr) current.nrSaBands else combo.nr
        )
    }
}

/** The LTE primary's band, null when not on LTE or NSA. */
fun primaryLteBand(s: NetworkSnapshot): Int? {
    if (s.mode != ServiceMode.LTE && s.mode != ServiceMode.NR_NSA) return null
    val c = s.carrierGroups.firstOrNull()?.carriers?.firstOrNull() ?: s.endc?.carriers?.firstOrNull() ?: return null
    return bandNumber(c.band, "B") ?: lteBandForEarfcn(channel(c).toInt())
}

/** The LTE primary cell, null when not on LTE or NSA. */
fun primaryLteCell(s: NetworkSnapshot): LteCell? {
    if (s.mode != ServiceMode.LTE && s.mode != ServiceMode.NR_NSA) return null
    val c = s.carrierGroups.firstOrNull()?.carriers?.firstOrNull() ?: s.endc?.carriers?.firstOrNull() ?: return null
    return cell(channel(c), c.pci, c.rsrp)
}

/** Every LTE cell in [s] that could be a primary: serving ones, then neighbours strong enough. */
fun allLteCells(s: NetworkSnapshot): List<LteCell> {
    val serving = (s.endc ?: s.carrierGroups.firstOrNull())?.carriers.orEmpty().takeIf { s.mode == ServiceMode.LTE || s.mode == ServiceMode.NR_NSA }.orEmpty()
        .filter { it.band?.startsWith("n") != true && it.role != "SCG" && it.nr == null }
        .mapNotNull { c -> cell(channel(c), c.pci, c.rsrp) }
    val near = s.neighbors.filter { it.rat == Rat.LTE }.mapNotNull { n ->
        val rsrp = n.metrics.firstOrNull { it.kind == MetricKind.RSRP }?.value
        // Weaker than this the phone couldn't hold it as its primary.
        if (rsrp == null || rsrp < -120) null else cell(n.channel, n.id.toIntOrNull(), rsrp)
    }
    return (serving + near).distinctBy { it.earfcn to it.pci }
}

/** The LTE cells in [s], one per band: the serving one where there is one (known to work), else the strongest neighbour. */
fun lteCells(s: NetworkSnapshot): List<LteCell> {
    val servingKeys = (s.endc ?: s.carrierGroups.firstOrNull())?.carriers.orEmpty().map { channel(it).toInt() to it.pci }.toSet()
    val (mine, near) = allLteCells(s).partition { (it.earfcn to it.pci) in servingKeys }
    val best = strongest(mine)
    return (best + strongest(near).filter { n -> best.none { it.band == n.band } }).sortedBy { it.band }
}

/** The strongest [perBand] cells of each band, by band, to try as the primary. */
fun mainCandidates(cells: Collection<LteCell>, perBand: Int): List<LteCell> =
    cells.groupBy { it.earfcn to it.pci }.map { (_, same) -> same.maxBy { it.rsrp ?: -200.0 } }
        .groupBy { it.band }.toSortedMap().flatMap { (_, same) -> same.sortedByDescending { it.rsrp ?: -200.0 }.take(perBand) }

/** The best cell of each band. */
fun strongest(cells: List<LteCell>): List<LteCell> =
    cells.groupBy { it.band }.map { (_, same) -> same.maxBy { it.rsrp ?: -200.0 } }.sortedBy { it.band }

private fun cell(channel: Long, pci: Int?, rsrp: Double?): LteCell? {
    val earfcn = channel.toInt().takeIf { it > 0 } ?: return null
    return LteCell(lteBandForEarfcn(earfcn) ?: return null, earfcn, pci ?: return null, rsrp)
}

/**
 * The NR bands in use in [s]. Where a frequency lies in two bands (n77 and
 * n78), the one in [allowed] is meant: the modem can't be on the other.
 */
fun nrBands(s: NetworkSnapshot, allowed: Set<Int>): Set<Int> {
    val carriers = when (s.mode) {
        ServiceMode.NR_NSA -> s.endc?.carriers.orEmpty().filter { it.band?.startsWith("n") == true || it.role == "SCG" || it.nr != null }
        ServiceMode.NR_SA -> s.carrierGroups.firstOrNull()?.carriers.orEmpty()
        else -> emptyList()
    }
    // Without DIAG, SA lists only the secondaries; the primary is in its card.
    val card = s.cells.firstOrNull { it.rat == Rat.NR }?.fields?.firstOrNull { it.label == "NARFCN" }?.value?.toLongOrNull()
        ?.takeIf { s.mode == ServiceMode.NR_SA }
    val named = carriers.mapNotNull { bandNumber(it.band, "n") }.filter { it in allowed }
    val derived = (carriers.filter { bandNumber(it.band, "n") !in allowed }.map(::channel) + listOfNotNull(card))
        .mapNotNull { ch -> nrBandsForArfcn(ch, allowed).firstOrNull { it in allowed } }
    return (named + derived).toSet()
}

/** 28 from "B28"; null for a doubtful one such as "n77/78". */
private fun bandNumber(label: String?, prefix: String): Int? = label?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toIntOrNull()

private fun channel(c: Carrier): Long = c.channel.substringBefore(' ').toLongOrNull() ?: 0L

/** One combination's outcome: every measured run, and what was used in the fastest. */
data class ComboResult(
    val combo: Combo,
    val runs: List<Double> = emptyList(),
    val aggregate: Aggregate? = null,
    val mode: ServiceMode? = null,
    val failure: SpeedFinder.Failure? = null,
    val detail: String? = null,
    /** The LTE primary it really ran on. */
    val on: LteCell? = null,
    /** Both primaries, to lock. */
    val cells: CellPlan = CellPlan()
) {
    /** False when a main cell was asked for and the phone was on another. */
    val mainHeld: Boolean get() = combo.main == null || on == null || (on.earfcn == combo.main.earfcn && on.pci == combo.main.pci)

    val mbps: Double? get() = if (runs.isEmpty()) null else runs.average()

    /** False when 5G was asked for and not given. */
    val reached: Boolean get() = when {
        mode == null -> true
        combo.sa -> mode == ServiceMode.NR_SA
        combo.nr.isNotEmpty() -> mode == ServiceMode.NR_NSA
        else -> true
    }

    /** Every band asked for was in use at once. */
    val full: Boolean get() {
        val used = aggregate?.bands?.split(" + ").orEmpty()
            // "n77/78" stands for either.
            .flatMap { b -> if ('/' in b) b.removePrefix("n").split('/').map { "n$it" } else listOf(b) }.toSet()
        return failure == null && combo.label.split(" + ").all { it in used }
    }

    /** With a second run of the same combination. A failed run leaves the first as it is. */
    fun plus(o: ComboResult): ComboResult = if (o.runs.isEmpty()) this else {
        val better = (o.runs.max()) > (runs.maxOrNull() ?: 0.0)
        copy(runs = runs + o.runs, aggregate = if (better) o.aggregate else aggregate, mode = if (better) o.mode else mode, failure = null, detail = null,
            on = if (better) o.on else on, cells = if (better) o.cells else cells)
    }
}

/** Fastest first, the failed ones last. */
fun ranked(results: List<ComboResult>): List<ComboResult> = results.sortedByDescending { it.mbps ?: -1.0 }

/**
 * The combination to recommend. Within 10% two runs of the same bands differ as
 * much, so there the one that restricts the phone least wins: no locked cell,
 * then more bands.
 */
fun bestCombo(results: List<ComboResult>): ComboResult? {
    val top = results.maxOfOrNull { it.mbps ?: 0.0 }?.takeIf { it > 0 } ?: return null
    return results.filter { (it.mbps ?: 0.0) >= top * 0.9 }.maxWithOrNull(
        compareBy<ComboResult>({ it.reached && it.mainHeld }, { it.combo.main == null }, { it.combo.size }, { it.mbps!! })
    )
}
