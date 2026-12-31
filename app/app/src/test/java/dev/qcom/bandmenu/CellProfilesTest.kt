package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CellProfilesTest {
    private val b3 = PlanCell(Rat.LTE, 1450, 159, 3)
    private val b28 = PlanCell(Rat.LTE, 9260, 394, 28)
    private val b1 = PlanCell(Rat.LTE, 500, 256, 1)
    private val n78 = PlanCell(Rat.NR, 640704, 855, 78, 30)
    private val n40 = PlanCell(Rat.NR, 462270, null, 40, 30)
    private val home = CellPlan(listOf(b3, b28, b1), listOf(n78, n40))
    private val work = CellPlan(listOf(b28))
    private lateinit var context: FakeContext
    private val names get() = CellProfiles.list.value.map { it.name }

    @Before
    fun start() { context = FakeContext(); CellProfiles.load(context) }

    @Test
    fun aProfileSurvivesARestartWithItsRoles() {
        CellProfiles.save(context, "Home, fast", home)
        CellProfiles.save(context, "\u0627\u0644\u0628\u064A\u062A", work)
        CellProfiles.load(context)
        assertEquals(listOf("Home, fast", "\u0627\u0644\u0628\u064A\u062A"), names)
        assertEquals(home, CellProfiles.list.value[0].plan)
        assertEquals("P", CellProfiles.list.value[0].plan.role(b3))
        assertEquals("no PCI stays no PCI", null, CellProfiles.list.value[0].plan.nr[1].pci)
    }

    @Test
    fun names() {
        CellProfiles.save(context, "  Home   A ", home)
        assertEquals(listOf("Home A"), names)
        CellProfiles.save(context, "home a", work)
        assertEquals("the same name again replaces it", listOf("home a"), names)
        assertEquals(work, CellProfiles.list.value.single().plan)
        CellProfiles.save(context, "   ", home)
        CellProfiles.save(context, "Nothing chosen", CellPlan())
        assertEquals(1, names.size)
        CellProfiles.save(context, "x".repeat(200), home)
        assertEquals(CellProfiles.MAX_NAME, names.last().length)
    }

    @Test
    fun renameAndDelete() {
        CellProfiles.save(context, "A", home)
        CellProfiles.save(context, "B", work)
        val a = CellProfiles.list.value[0]
        assertFalse("taken", CellProfiles.rename(context, a, "b"))
        assertFalse(CellProfiles.rename(context, a, " "))
        assertTrue("only its case", CellProfiles.rename(context, a, "a"))
        assertTrue(CellProfiles.rename(context, CellProfiles.list.value[0], "Office"))
        assertEquals("in its place", listOf("Office", "B"), names)
        CellProfiles.remove(context, CellProfiles.list.value[0])
        CellProfiles.load(context)
        assertEquals(listOf("B"), names)
    }

    @Test
    fun damagedDataLosesOnlyWhatIsDamaged() {
        assertEquals(emptyList<CellProfile>(), CellProfiles.decode("not json"))
        assertEquals(emptyList<CellProfile>(), CellProfiles.decode(null))
        val good = CellProfiles.encode(listOf(CellProfile("A", home)))
        assertEquals(listOf(CellProfile("A", home)), CellProfiles.decode(good.dropLast(1) + ",{\"name\":\"B\"},{\"name\":\"C\",\"cells\":[{\"rat\":\"7G\"}]}]"))
    }

    @Test
    fun whichProfileIsChosen() {
        assertTrue("secondaries in another order", home.sameCells(CellPlan(listOf(b3, b1, b28), listOf(n78, n40))))
        assertFalse("another primary", home.sameCells(home.primary(b28)))
        assertFalse(home.sameCells(home.toggle(n40)))
        assertFalse("nothing chosen isn't a profile", CellPlan().sameCells(CellPlan()))
    }
}
