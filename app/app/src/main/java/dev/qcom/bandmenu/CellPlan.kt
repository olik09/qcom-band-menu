package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.LockTarget
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.Rat
import dev.qcom.bandmenu.network.SeenNrArfcn
import dev.qcom.bandmenu.network.ServiceMode
import dev.qcom.bandmenu.network.lteBandForEarfcn
import dev.qcom.bandmenu.network.nrBandForArfcn
import dev.qcom.bandmenu.network.nrBandsForArfcn
import dev.qcom.bandmenu.network.nrLockScs
import dev.qcom.bandmenu.network.seenNrArfcns
import dev.qcom.bandmenu.network.servingLockTargets
import kotlin.math.roundToInt

/*
 * Several cells chosen together on the Cell-Lock page, each with a role. What
 * the phone can enforce differs by role: a primary is a cell lock; a secondary
 * can only be allowed, by leaving its band on, because the network picks the
 * secondaries. So the plan is applied as far as it goes and then checked
 * against what is really in use ([checkPlan]).
 */

/** One chosen row. [pci] null = the modem gave none (an NR secondary). */
data class PlanCell(val rat: Rat, val channel: Long, val pci: Int?, val band: Int?, val scsKhz: Int? = null) {
    fun same(o: PlanCell) = rat == o.rat && channel == o.channel && pci == o.pci
    fun entry() = pci?.let { LteCellLockEntry(pci = it, earfcn = channel.toInt()) }
    val label: String get() = (if (rat == Rat.NR) "n" else "B") + (band ?: "?") + (pci?.let { " \u00B7 $it" } ?: "")
}

/** [t] as a choice; null for a RAT that can't be combined. */
fun planCell(t: LockTarget, seen: List<SeenNrArfcn>, nrHardware: Set<Int>): PlanCell? = when (t.rat) {
    Rat.LTE -> PlanCell(Rat.LTE, t.channel, t.id.toIntOrNull(), t.band?.number ?: lteBandForEarfcn(t.channel.toInt()))
    Rat.NR -> PlanCell(Rat.NR, t.channel, t.id.toIntOrNull(), t.band?.number ?: nrBandForArfcn(t.channel, nrHardware),
        nrLockScs(t.channel, seen, nrHardware) ?: t.scsKhz)
    else -> null
}

/** The first of each list is the primary, the rest are its secondaries in order. */
data class CellPlan(
    val lte: List<PlanCell> = emptyList(), val nr: List<PlanCell> = emptyList(),
    /** PCIs that may stand in for the 4G primary, on its channel ([mainCells]). */
    val backups: List<Int> = emptyList()
) {
    /** What to lock 4G to. */
    val lteLocks: List<LteCellLockEntry> get() = lte.firstOrNull()?.entry()?.let { p -> listOf(p) + backups.map { LteCellLockEntry(pci = it, earfcn = p.earfcn) } }.orEmpty()
    /** "B3 · 258 (4, 259) + n78 · 56" */
    val mainsLabel: String get() = cells.joinToString(" + ") { c -> c.label + if (backups.isNotEmpty() && c === lte.firstOrNull()) backups.joinToString(", ", " (", ")") else "" }
    val isEmpty get() = lte.isEmpty() && nr.isEmpty()
    val cells get() = lte + nr

    private fun edit(rat: Rat, change: (List<PlanCell>) -> List<PlanCell>) =
        if (rat == Rat.LTE) copy(lte = change(lte)) else copy(nr = change(nr))

    /** Adds [c] as the last one of its RAT, or takes it out. */
    fun toggle(c: PlanCell) = edit(c.rat) { l -> if (l.any { it.same(c) }) l.filterNot { it.same(c) } else l + c }

    /** The same cells in the same roles; the order of the secondaries is the network's anyway. */
    fun sameCells(o: CellPlan): Boolean {
        fun key(l: List<PlanCell>) = l.firstOrNull()?.let { it.channel to it.pci } to l.drop(1).map { it.channel to it.pci }.toSet()
        return !isEmpty && key(lte) == key(o.lte) && key(nr) == key(o.nr)
    }

    /** Moves [c] to the front. */
    fun primary(c: PlanCell) = edit(c.rat) { l -> l.filter { it.same(c) } + l.filterNot { it.same(c) } }

    /** "P", "S1", "S2"...; null when not chosen. */
    fun role(c: PlanCell): String? = (if (c.rat == Rat.LTE) lte else nr).indexOfFirst { it.same(c) }
        .let { if (it < 0) null else if (it == 0) "P" else "S$it" }

    val lteBands: Set<Int> get() = lte.mapNotNull { it.band }.toSet()

    /** Every band a chosen frequency can belong to: 3.6 GHz is n77 and n78, and
     *  the modem uses it under one of the two without saying which. */
    fun nrBands(hardware: Set<Int>): Set<Int> = nr.flatMap { nrBandsForArfcn(it.channel, hardware) }.filter { it in hardware }.toSet()

    /** The bands to set on top of [current]. Without 4G rows the 4G bands stay; without 5G rows 5G is off. */
    fun state(current: SimState, m: ModemTraits): SimState = comboState(
        Combo(lteBands.ifEmpty { current.lteBands }, nrBands(m.hardware.nr)), current, m.independentNr
    )
}

/** A carrier as one reading has it. */
private class Used(val rat: Rat, val channel: Long, val pci: Int?, val band: Int?, val primary: Boolean, val active: Boolean)

private fun usedIn(s: NetworkSnapshot): List<Used> {
    val rows = servingLockTargets(s)
    val carriers = s.endc?.carriers ?: s.carrierGroups.filter { it.table }.flatMap { it.carriers }
    val first = mutableSetOf<Rat>()
    return rows.map { t ->
        // The tables' order: each RAT's primary comes first.
        val c = carriers.firstOrNull { it.channel.substringBefore(' ').toLongOrNull() == t.channel && (it.pci == null || it.pci.toString() == t.id) }
        Used(t.rat, t.channel, t.id.toIntOrNull(), t.band?.number, primary = first.add(t.rat), active = c == null || inUse(c))
    }
}

/**
 * The primaries [readings] were on most of the time, to lock: one 4G and one 5G
 * cell at most. Which 5G cell leads matters as much as the bands: the same
 * three gave 112 Mbps led by n78 and a quarter of it led by n40.
 */
fun mainCells(readings: List<NetworkSnapshot>, nrHardware: Set<Int>): CellPlan {
    fun most(rat: Rat, of: List<NetworkSnapshot>): PlanCell? = of
        .mapNotNull { s -> servingLockTargets(s).firstOrNull { it.rat == rat }?.let { planCell(it, seenNrArfcns(s), nrHardware) } }
        .filter { it.pci != null && it.channel > 0 }
        .groupBy { it.channel to it.pci }.values.maxByOrNull { it.size }?.last()
    val lte = most(Rat.LTE, readings.filter { it.mode == ServiceMode.LTE || it.mode == ServiceMode.NR_NSA })
    val nr = most(Rat.NR, readings.filter { s ->
        s.mode == ServiceMode.NR_SA || (s.mode == ServiceMode.NR_NSA && primaryLteCell(s)?.let { it.earfcn.toLong() == lte?.channel && it.pci == lte.pci } == true)
    })
    // Locked to one cell alone, a phone at the edge of it fell to 2G although others on the
    // channel were as strong. Those keep the band and the 5G cell just as well.
    fun rsrp(of: (LteCell) -> Boolean) = readings.flatMap(::allLteCells).filter { it.earfcn.toLong() == lte?.channel && of(it) }.mapNotNull { it.rsrp }
    val mine = rsrp { it.pci == lte?.pci }.takeIf { it.isNotEmpty() }?.average()
    val backups = if (mine == null) emptyList() else readings.flatMap(::allLteCells).filter { it.earfcn.toLong() == lte?.channel && it.pci != lte.pci }
        .map { it.pci }.distinct().map { p -> p to rsrp { it.pci == p } }.filter { it.second.isNotEmpty() && it.second.average() >= mine - BACKUP_DB }
        .sortedByDescending { it.second.average() }.take(MAX_BACKUPS).map { it.first }.sorted()
    return CellPlan(listOfNotNull(lte), listOfNotNull(nr), backups)
}

private const val BACKUP_DB = 6
private const val MAX_BACKUPS = 4

enum class PlanStatus {
    /** In use in the role chosen. */
    ACTIVE,
    /** Set up by the network, idle at the time. */
    READY,
    /** In use, but not as the primary it was chosen to be. */
    OTHER_ROLE,
    /** Its band is in use on another frequency. */
    OTHER_CHANNEL,
    MISSING
}

data class PlanCheck(val status: Map<PlanCell, PlanStatus>, /** Every chosen cell was there in one reading. */ val together: Boolean)

/** What came of [plan], from readings taken during a download: secondaries come and go, so the best of each counts. */
fun checkPlan(plan: CellPlan, readings: List<NetworkSnapshot>): PlanCheck {
    fun status(c: PlanCell, primary: Boolean, used: List<Used>): PlanStatus {
        val mine = used.filter { it.rat == c.rat }
        // A secondary's PCI is the network's choice; the primary has to be the very cell.
        val hit = mine.firstOrNull { it.channel == c.channel && (!primary || c.pci == null || it.pci == c.pci) && (!primary || it.primary) }
        return when {
            hit != null -> if (hit.active) PlanStatus.ACTIVE else PlanStatus.READY
            primary && mine.any { it.channel == c.channel && (c.pci == null || it.pci == null || it.pci == c.pci) } -> PlanStatus.OTHER_ROLE
            mine.any { it.channel != c.channel && it.band != null && it.band == c.band } -> PlanStatus.OTHER_CHANNEL
            else -> PlanStatus.MISSING
        }
    }
    val rounds = readings.filter { it.mode in setOf(ServiceMode.LTE, ServiceMode.NR_NSA, ServiceMode.NR_SA) }.map(::usedIn).map { used ->
        plan.lte.mapIndexed { i, c -> c to status(c, i == 0, used) }.toMap() + plan.nr.mapIndexed { i, c -> c to status(c, i == 0, used) }
    }
    return PlanCheck(
        status = plan.cells.associateWith { c -> rounds.minOfOrNull { it.getValue(c) } ?: PlanStatus.MISSING },
        together = rounds.any { r -> r.isNotEmpty() && r.values.all { it == PlanStatus.ACTIVE || it == PlanStatus.READY } }
    )
}

/** The phone isn't on the 4G cell that was locked. */
data class PrimaryMiss(
    val want: PlanCell,
    val on: LteCell,
    /** It was there at first, and then was moved away. */
    val back: Boolean,
    /** How much stronger [on] is than [want], in dB, when they share a channel and so disturb each other. */
    val strongerBy: Int?
)

/** Where the phone is at the end of [readings], if that isn't the 4G primary of [plan]. */
fun primaryMiss(plan: CellPlan, readings: List<NetworkSnapshot>): PrimaryMiss? {
    val want = plan.lte.firstOrNull()?.takeIf { it.pci != null } ?: return null
    fun wanted(c: LteCell) = c.earfcn.toLong() == want.channel && c.pci == want.pci
    val on = readings.mapNotNull(::primaryLteCell)
    val last = on.lastOrNull()?.takeIf { !wanted(it) } ?: return null
    val gaps = if (last.earfcn.toLong() != want.channel) emptyList() else readings.mapNotNull { s ->
        val cells = allLteCells(s)
        val mine = cells.firstOrNull(::wanted)?.rsrp
        val other = cells.firstOrNull { it.earfcn == last.earfcn && it.pci == last.pci }?.rsrp
        if (mine == null || other == null) null else other - mine
    }
    return PrimaryMiss(want, last, back = on.any(::wanted), strongerBy = gaps.takeIf { it.isNotEmpty() }?.average()?.roundToInt())
}
