package com.drdisagree.teledrive.presentation

import com.drdisagree.teledrive.presentation.navigation.TabSwitch
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.NavGraph.Companion.findStartDestination
import com.drdisagree.teledrive.presentation.navigation.Route
import com.drdisagree.teledrive.presentation.navigation.TopLevelDestination
import com.drdisagree.teledrive.presentation.navigation.isReadyForNavigation

internal fun navigateTopLevel(
    navController: NavHostController,
    tabSwitch: TabSwitch,
    from: Int,
    destination: TopLevelDestination
) {
    if (!navController.isReadyForNavigation) return
    val chatsFirst = navController.graph.findStartDestination().hasRoute(Route.Chats::class)
    val chatTabs = listOf(TopLevelDestination.CHATS,TopLevelDestination.FILES,TopLevelDestination.SETTINGS)
    if (chatsFirst && destination in chatTabs) {
        tabSwitch.begin(from,chatTabs.indexOf(destination))
        if (destination == TopLevelDestination.CHATS) {
            navController.popBackStack(Route.Chats, inclusive = false, saveState = true)
        } else navController.navigate(destination.route) {
            popUpTo(Route.Chats) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
        return
    }
    tabSwitch.begin(from, destination.ordinal)
    while (navController.previousBackStackEntry?.destination?.hasRoute(Route.Home::class) == false) {
        if (!navController.popBackStack()) break
    }

    val leavingTab = TopLevelDestination.entries.any {
        navController.currentDestination?.hasRoute(it.route::class) == true
    }

    if (destination == TopLevelDestination.HOME) {
        navController.popBackStack(Route.Home, inclusive = false, saveState = leavingTab)
        return
    }

    navController.navigate(destination.route) {
        popUpTo(Route.Home) { saveState = leavingTab }
        launchSingleTop = true
        restoreState = true
    }
}
