package io.gitshard.gitshard.navigation

import androidx.compose.runtime.Stable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey

@Stable
class Navigator(val backStack: NavBackStack<NavKey>) {

    fun navigate(route: Route) {
        if (backStack.lastOrNull() == route) return
        Snapshot.withMutableSnapshot {
            backStack.removeAll { it == route }
            backStack.add(route)
        }
    }

    fun replaceAll(route: Route) {
        if (backStack.size == 1 && backStack.first() == route) return
        Snapshot.withMutableSnapshot {
            backStack.clear()
            backStack.add(route)
        }
    }

    fun pop(): Boolean {
        if (backStack.size <= 1) return false
        backStack.removeLastOrNull()
        return true
    }
}
