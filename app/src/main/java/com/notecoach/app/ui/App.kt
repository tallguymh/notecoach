package com.notecoach.app.ui

import androidx.compose.runtime.Composable
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.notecoach.app.AppState

object Routes {
    const val HOME = "home"
    const val IMPORT = "import"
    const val ONLINE_SEARCH = "online-search"
    const val EDITOR = "editor/{id}"
    fun editor(id: String) = "editor/$id"
    const val PRACTICE = "practice/{id}"
    fun practice(id: String) = "practice/$id"
    const val TAKE = "take"
    const val RECITE = "recite"
    const val SETTINGS = "settings"
    const val TUNING = "tuning"
}

@Composable
fun App(state: AppState) {
    val nav = rememberNavController()
    NavHost(navController = nav, startDestination = Routes.HOME) {
        composable(Routes.HOME) {
            HomeScreen(
                state = state,
                onNew = { nav.navigate(Routes.IMPORT) },
                onSearchOnline = { nav.navigate(Routes.ONLINE_SEARCH) },
                onEdit = { id -> nav.navigate(Routes.editor(id)) },
                onPractice = { id -> nav.navigate(Routes.practice(id)) },
                onTake = { nav.navigate(Routes.TAKE) },
                onSettings = { nav.navigate(Routes.SETTINGS) },
                onRecite = { nav.navigate(Routes.RECITE) },
            )
        }
        composable(Routes.IMPORT) {
            ImportScreen(
                state = state,
                onDone = { id -> nav.navigate(Routes.editor(id)) },
                onBack = { nav.popBackStack() },
            )
        }
        composable(Routes.ONLINE_SEARCH) {
            OnlineSearchScreen(
                state = state,
                onDone = { id ->
                    nav.navigate(Routes.editor(id)) {
                        popUpTo(Routes.HOME)
                    }
                },
                onBack = { nav.popBackStack() },
            )
        }
        composable(
            route = Routes.EDITOR,
            arguments = listOf(navArgument("id") { type = NavType.StringType }),
        ) { entry ->
            val id = entry.arguments?.getString("id").orEmpty()
            EditorScreen(
                state = state,
                id = id,
                onBack = { nav.popBackStack() },
                onPractice = { nav.navigate(Routes.practice(id)) },
            )
        }
        composable(
            route = Routes.PRACTICE,
            arguments = listOf(navArgument("id") { type = NavType.StringType }),
        ) { entry ->
            val id = entry.arguments?.getString("id").orEmpty()
            PracticeScreen(state = state, id = id, onBack = { nav.popBackStack() })
        }
        composable(Routes.TAKE) {
            TakeScreen(state = state, onBack = { nav.popBackStack() })
        }
        composable(Routes.RECITE) {
            ReciteScreen(state = state, onBack = { nav.popBackStack() })
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(state = state, onBack = { nav.popBackStack() }, onTune = { nav.navigate(Routes.TUNING) })
        }
        composable(Routes.TUNING) {
            TuningScreen(state = state, onBack = { nav.popBackStack() })
        }
    }
}