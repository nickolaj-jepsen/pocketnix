package dev.nickolaj.pocketnix.ui.shell

import android.view.KeyEvent
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.ui.shell.Modifier.ALT
import dev.nickolaj.pocketnix.ui.shell.Modifier.CTRL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerticalWorkspacesTest {
    private fun host(id: String, connected: Boolean = false, focused: Boolean = false) = WorkspaceSummary(id, id, local = id == "phone", GuestStatus(VmPhase.Stopped, boots = id == "phone"), connected, focused = focused)

    @Test
    fun onlyConnectedHostsAndTheFocusedOneAreStacked() {
        val phone = host("phone")
        val desk = host("desk", connected = true, focused = true)
        assertEquals("an unused VM is no second host", listOf(desk), listOf(phone, desk).stacked())
        val lab = host("lab", connected = true)
        assertEquals(listOf(desk, lab), listOf(phone, desk, lab).stacked())
        val off = host("phone", focused = true)
        assertEquals("the one in front stays, whatever its state", listOf(off, lab), listOf(off, lab).stacked())
    }

    @Test
    fun workspaceMotionAppliesEdgeResistanceAtEnds() {
        assertEquals(20f, WorkspaceMotion.offset(80f, index = 0, count = 3), 0.01f)
        assertEquals(-80f, WorkspaceMotion.offset(-80f, index = 0, count = 3), 0.01f)
        assertEquals(80f, WorkspaceMotion.offset(80f, index = 1, count = 3), 0.01f)
        assertEquals(-20f, WorkspaceMotion.offset(-80f, index = 2, count = 3), 0.01f)
        assertEquals(0f, WorkspaceMotion.offset(80f, index = 0, count = 1), 0.01f)
    }

    @Test
    fun workspaceMotionHysteresisAndTargetSelection() {
        val d = 1f
        assertEquals(0, WorkspaceMotion.leaning(-55f, index = 0, count = 3, density = d, previous = 0))
        assertEquals(1, WorkspaceMotion.leaning(-56f, index = 0, count = 3, density = d, previous = 0))
        assertEquals("hysteresis holds until past back ratio", 1, WorkspaceMotion.leaning(-44f, index = 0, count = 3, density = d, previous = 1))
        assertEquals(0, WorkspaceMotion.leaning(-40f, index = 0, count = 3, density = d, previous = 1))

        assertEquals(1, WorkspaceMotion.target(dy = -60f, vy = 0f, index = 0, count = 3, density = d))
        assertEquals(0, WorkspaceMotion.target(dy = 60f, vy = 0f, index = 1, count = 3, density = d))
        assertEquals("fast flick up switches to next", 1, WorkspaceMotion.target(dy = -10f, vy = -500f, index = 0, count = 3, density = d))
        assertEquals("fast flick down switches to previous", 0, WorkspaceMotion.target(dy = 10f, vy = 500f, index = 1, count = 3, density = d))
        assertEquals("clamps at bottom edge", 2, WorkspaceMotion.target(dy = -100f, vy = -800f, index = 2, count = 3, density = d))
    }

    @Test
    fun stripTouchSwitchesToVerticalWorkspaceDragWhenEnabled() {
        val t = StripTouch(1f)
        assertEquals(StripAction.None, t.down(200f, 300f, 400f, finger = true, edges = true, moving = false, overview = true, verticalWorkspaces = true))
        assertEquals(StripAction.WorkspaceDrag(-25f), t.move(202f, 275f))
        assertEquals(StripAction.WorkspaceDrag(-60f), t.move(204f, 240f))
        assertEquals(StripAction.WorkspaceRelease(-60f, -600f), t.up(240f, 0f, -600f))

        // Horizontal drag still moves the strip horizontally without vertical zoom.
        t.down(200f, 300f, 400f, finger = true, edges = true, moving = false, overview = true, verticalWorkspaces = true)
        assertEquals(StripAction.Grab, t.move(175f, 302f))
        assertEquals(StripAction.Drag(-25f, 0f), t.move(150f, 340f))

        // Cancel emits WorkspaceCancel.
        t.down(200f, 300f, 400f, finger = true, edges = true, moving = false, overview = true, verticalWorkspaces = true)
        t.move(200f, 270f)
        assertEquals(StripAction.WorkspaceCancel, t.cancel())
    }

    @Test
    fun captionCloseHitRectTargetsRightEdgeOfCaption() {
        val rect = StripCaptions.closeHitRect(left = 40f, top = 200f, width = 240f, density = 1f)
        assertTrue("right end of caption hits close", rect.contains(270f, 180f))
        assertFalse("left title area does not hit close", rect.contains(80f, 180f))
    }

    @Test
    fun workspaceShortcutsMapCorrectly() {
        val keys = ShellKeys(setOf(CTRL, ALT))
        val pressed = setOf(CTRL, ALT)
        assertEquals(KeyResult.Act(ShellAction.WORKSPACE_PREV, pressed), keys.key(KeyEvent.KEYCODE_PAGE_UP, down = true, repeat = false, pressed = pressed))
        assertEquals(KeyResult.Act(ShellAction.WORKSPACE_NEXT, pressed), keys.key(KeyEvent.KEYCODE_PAGE_DOWN, down = true, repeat = false, pressed = pressed))
        assertEquals(KeyResult.Act(ShellAction.HOSTS, pressed), keys.key(KeyEvent.KEYCODE_G, down = true, repeat = false, pressed = pressed))

        val strip = Strip("local")
        assertEquals(ShellMove.WorkspaceStep(-1), shellMove(ShellAction.WORKSPACE_PREV, strip, overview = true))
        assertEquals(ShellMove.WorkspaceStep(1), shellMove(ShellAction.WORKSPACE_NEXT, strip, overview = true))
        assertEquals(ShellMove.Hosts, shellMove(ShellAction.HOSTS, strip, overview = false))
    }

    @Test
    fun multiHostOverviewPlanReservesTopAndBottomPeekRoom() {
        val single = overviewPlan(800, 1f, multiHost = false)
        val multi = overviewPlan(800, 1f, multiHost = true)
        assertTrue("more room above cards for top peek + active host header", multi.cards > single.cards)
        val roomBelowCardsAbovePane = (800 - PANE_DP) - multi.pane
        assertTrue("room kept between cards and overview pane for bottom peek: $roomBelowCardsAbovePane", roomBelowCardsAbovePane >= 44)
    }
}
