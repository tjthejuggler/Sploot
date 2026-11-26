package com.example.sploot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ShowChart
import androidx.compose.material.icons.rounded.Assessment
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.sploot.di.AppContainer
import com.example.sploot.ui.screens.ExportScreen
import com.example.sploot.ui.screens.ExportViewModel
import com.example.sploot.ui.screens.HomeScreen
import com.example.sploot.ui.screens.ProcessingScreen
import com.example.sploot.ui.screens.ProcessingViewModel
import com.example.sploot.ui.screens.RecordViewModel
import com.example.sploot.ui.screens.SettingsScreen
import com.example.sploot.ui.screens.SettingsViewModel
import com.example.sploot.ui.dream.DreamFadeController
import com.example.sploot.ui.dream.DreamLinger
import com.example.sploot.ui.screens.NightDetailScreen
import com.example.sploot.ui.screens.NightDetailViewModel
import com.example.sploot.ui.screens.TrendsScreen
import com.example.sploot.ui.screens.TrendsViewModel
import com.example.sploot.ui.theme.SplootTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as SplootApplication).container
        setContent {
            SplootTheme {
                SplootApp(container)
            }
        }
    }
}

private data class TopDestination(val route: String, val label: String, val iconRes: Int)

private val destinations = listOf(
    TopDestination("home", "home", com.example.sploot.R.drawable.ic_nav_diary),
    TopDestination("trends", "trends", com.example.sploot.R.drawable.ic_nav_trends),
    TopDestination("settings", "settings", com.example.sploot.R.drawable.ic_nav_settings),
)

@Composable
fun SplootApp(container: AppContainer) {
    val nav: NavHostController = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()

    // dream: every navigation re-rolls the lingering dissolve — its sweep
    // angle, softness and how long the old screen is remembered for.
    val dreamFade = remember { DreamFadeController() }
    var lastDestId by remember { mutableIntStateOf(Int.MIN_VALUE) }
    val destId = backStack?.destination?.id ?: Int.MIN_VALUE
    if (destId != lastDestId) {
        lastDestId = destId
        dreamFade.onNavigate()
    }
    val currentRoute = backStack?.destination?.route

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (currentRoute in destinations.map { it.route }) {
                // nearly invisible navigation: transparent, no container,
                // no pill — a soft glow dot under the active destination
                NavigationBar(
                    containerColor = Color.Transparent,
                    tonalElevation = 0.dp,
                ) {
                    destinations.forEach { d ->
                        val selected = currentRoute == d.route
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                nav.navigate(d.route) {
                                    popUpTo("home") { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    androidx.compose.foundation.Image(
                                        painter = androidx.compose.ui.res.painterResource(d.iconRes),
                                        contentDescription = d.label,
                                        colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                                            if (selected) MaterialTheme.colorScheme.onSurface
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        ),
                                        modifier = Modifier.size(26.dp),
                                    )
                                    // soft glow dot: the only active indication
                                    Box(
                                        Modifier
                                            .padding(top = 3.dp)
                                            .size(5.dp)
                                            .alpha(if (selected) 1f else 0f)
                                            .background(
                                                MaterialTheme.colorScheme.primary,
                                                CircleShape,
                                            ),
                                    )
                                }
                            },
                            label = null,
                            colors = NavigationBarItemDefaults.colors(
                                indicatorColor = Color.Transparent,
                                selectedIconColor = MaterialTheme.colorScheme.onSurface,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = nav,
            startDestination = "home",
            modifier = Modifier.padding(innerPadding),
            // dream: the outgoing screen lingers well beyond a normal
            // cross-fade; DreamLinger makes its letting-go uneven.
            enterTransition = { fadeIn(tween((dreamFade.lingerMs * 0.5f).toInt(), easing = LinearEasing)) },
            exitTransition = { fadeOut(tween(dreamFade.lingerMs, easing = LinearEasing)) },
            popEnterTransition = { fadeIn(tween((dreamFade.lingerMs * 0.5f).toInt(), easing = LinearEasing)) },
            popExitTransition = { fadeOut(tween(dreamFade.lingerMs, easing = LinearEasing)) },
        ) {
            composable("home") {
                val vm: RecordViewModel = viewModel(factory = RecordViewModel.factory(container))
                DreamLinger(dreamFade) {
                    HomeScreen(
                        viewModel = vm,
                        onProcessRecorded = { sid -> nav.navigate("processing/$sid") },
                        onProcessSnoop = { sid, uri -> nav.navigate("processing/$sid?snoopUri=$uri") },
                        onOpenNight = { sid -> nav.navigate("night/$sid") },
                    )
                }
            }

            composable(
                route = "night/{sessionId}",
                arguments = listOf(androidx.navigation.navArgument("sessionId") { }),
            ) { entry ->
                val sid = entry.arguments?.getString("sessionId") ?: return@composable
                val vm: NightDetailViewModel = viewModel(factory = NightDetailViewModel.factory(container))
                DreamLinger(dreamFade) {
                    NightDetailScreen(
                        viewModel = vm,
                        sessionId = sid,
                    )
                }
            }

            composable(
                route = "processing/{sessionId}?snoopUri={snoopUri}",
                arguments = listOf(
                    androidx.navigation.navArgument("sessionId") { },
                    androidx.navigation.navArgument("snoopUri") {
                        defaultValue = ""
                        androidx.navigation.NavType.StringType
                    },
                ),
            ) { entry ->
                val sid = entry.arguments?.getString("sessionId") ?: return@composable
                val snoop = entry.arguments?.getString("snoopUri")?.takeIf { it.isNotBlank() }
                    ?.let(android.net.Uri::parse)
                val vm: ProcessingViewModel = viewModel(factory = ProcessingViewModel.factory(container))
                DreamLinger(dreamFade) {
                    ProcessingScreen(
                        sessionId = sid,
                        snoopUri = snoop,
                        viewModel = vm,
                        onDone = { doneId ->
                            nav.navigate("night/$doneId") {
                                popUpTo("home")
                            }
                        },
                    )
                }
            }

            composable("trends") {
                val vm: TrendsViewModel = viewModel(factory = TrendsViewModel.factory(container))
                DreamLinger(dreamFade) { TrendsScreen(vm) }
            }

            composable("export") {
                val vm: ExportViewModel = viewModel(factory = ExportViewModel.factory(container))
                DreamLinger(dreamFade) { ExportScreen(vm) }
            }

            composable("settings") {
                val vm: SettingsViewModel = viewModel(factory = SettingsViewModel.factory(container))
                DreamLinger(dreamFade) { SettingsScreen(vm, onOpenExport = { nav.navigate("export") }) }
            }
        }
    }
}
