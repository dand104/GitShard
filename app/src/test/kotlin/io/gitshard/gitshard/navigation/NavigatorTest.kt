package io.gitshard.gitshard.navigation

import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigatorTest {

    @Test
    fun `deduplicates top route guards root pop and replaces stack atomically`() {
        val backStack = NavBackStack<NavKey>(Route.Workspace)
        val navigator = Navigator(backStack)

        assertFalse(navigator.pop())
        assertEquals(listOf(Route.Workspace), backStack.toList())

        val editor = Route.Editor("v1", "Home.md")
        navigator.navigate(editor)
        navigator.navigate(editor)
        assertEquals(listOf(Route.Workspace, editor), backStack.toList())

        assertTrue(navigator.pop())
        assertEquals(listOf(Route.Workspace), backStack.toList())
        assertFalse(navigator.pop())

        navigator.navigate(editor)
        navigator.replaceAll(Route.VaultSetup(canNavigateBack = false))
        assertEquals(listOf(Route.VaultSetup(canNavigateBack = false)), backStack.toList())

        navigator.replaceAll(Route.VaultSetup(canNavigateBack = false))
        assertEquals(listOf(Route.VaultSetup(canNavigateBack = false)), backStack.toList())

        navigator.replaceAll(Route.Workspace)
        val noteA = Route.Editor("v1", "A.md")
        val noteB = Route.Editor("v1", "B.md")
        navigator.navigate(noteA)
        navigator.navigate(noteB)
        navigator.navigate(noteA)
        assertEquals(listOf(Route.Workspace, noteB, noteA), backStack.toList())
        assertTrue(navigator.pop())
        assertEquals(listOf(Route.Workspace, noteB), backStack.toList())
    }
}
