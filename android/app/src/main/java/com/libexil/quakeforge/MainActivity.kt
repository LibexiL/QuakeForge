package com.libexil.quakeforge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.libexil.quakeforge.data.Repo
import com.libexil.quakeforge.data.Updater
import kotlinx.coroutines.launch
import com.libexil.quakeforge.notify.Notifier
import com.libexil.quakeforge.service.MonitorService
import com.libexil.quakeforge.service.Watchdog
import com.libexil.quakeforge.ui.DetailScreen
import com.libexil.quakeforge.ui.ListScreen
import com.libexil.quakeforge.ui.MapScreen
import com.libexil.quakeforge.ui.MapUi
import com.libexil.quakeforge.ui.QuakeTheme
import com.libexil.quakeforge.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    private val openKey = mutableStateOf<String?>(null)
    private val startTab = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Repo.init(this)
        openKey.value = intent?.getStringExtra(Notifier.EXTRA_KEY)
        startTab.value = intent?.getStringExtra("qf_tab")
        setContent {
            val s by Repo.prefs.state.collectAsStateWithLifecycle()
            QuakeTheme(s.theme, s.dynamicColor) { AppRoot(openKey, startTab) }
        }
        if (Repo.prefs.value.monitorBackground) MonitorService.start(this)
        Watchdog.schedule(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(Notifier.EXTRA_KEY)?.let { openKey.value = it }
    }

    override fun onStart() {
        super.onStart()
        Repo.acquire("ui")
        val app = applicationContext
        Repo.scope.launch { Updater.maybeCheck(app, 3_600_000L) }
    }

    override fun onStop() {
        Repo.release("ui")
        super.onStop()
    }
}

private fun NavHostController.goTab(route: String) {
    if (route == "list") {
        // The quake list is the root of the app: going "home" just drops everything above it.
        // (Restoring saved tab state for the root would bring back the tab we're leaving.)
        if (!popBackStack("list", inclusive = false)) navigate("list") { launchSingleTop = true }
        return
    }
    navigate(route) {
        popUpTo("list") { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
fun AppRoot(openKey: MutableState<String?>, startTab: MutableState<String?>) {
    val nav = rememberNavController()
    val ctx = LocalContext.current
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route ?: "list"

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        Repo.prefs.update { s -> s.copy(onboarded = true) }
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 && !Repo.prefs.value.onboarded &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        else if (!Repo.prefs.value.onboarded) Repo.prefs.update { it.copy(onboarded = true) }
    }
    val tab = startTab.value
    LaunchedEffect(tab) {
        if (tab == "map" || tab == "settings") { startTab.value = null; nav.goTab(tab) }
    }
    val trackReq by Repo.track.collectAsStateWithLifecycle()
    val settingsNow by Repo.prefs.state.collectAsStateWithLifecycle()
    LaunchedEffect(trackReq?.seq) {
        val t = trackReq ?: return@LaunchedEffect
        if (settingsNow.trackEnabled && settingsNow.trackOpenMap && !route.startsWith("map") &&
            !route.startsWith("event") && System.currentTimeMillis() - t.at < 60_000) nav.goTab("map")
    }
    val pending = openKey.value
    LaunchedEffect(pending) {
        if (pending != null) {
            openKey.value = null
            // "__latest__" opens the newest quake (used by the CI emulator check)
            val k = if (pending == "__latest__") Repo.events.value.firstOrNull()?.key else pending
            if (k != null && !k.startsWith("test-")) nav.navigate("event/" + Uri.encode(k))
        }
    }

    Scaffold(
        bottomBar = {
            if (!route.startsWith("event")) {
                NavigationBar {
                    NavigationBarItem(selected = route == "list", onClick = { nav.goTab("list") },
                        icon = { Icon(Icons.AutoMirrored.Filled.List, null) }, label = { Text("Quakes") })
                    NavigationBarItem(selected = route.startsWith("map"), onClick = { nav.goTab("map") },
                        icon = { Icon(Icons.Filled.Map, null) }, label = { Text("Map") })
                    NavigationBarItem(selected = route == "settings", onClick = { nav.goTab("settings") },
                        icon = { Icon(Icons.Filled.Settings, null) }, label = { Text("Settings") })
                }
            }
        },
    ) { pad ->
        NavHost(nav, startDestination = "list", modifier = Modifier.fillMaxSize().padding(bottom = pad.calculateBottomPadding())) {
            composable("list") {
                ListScreen(onOpen = { nav.navigate("event/" + Uri.encode(it)) }, onSettings = { nav.goTab("settings") })
            }
            composable("map") {
                MapScreen { nav.navigate("event/" + Uri.encode(it)) }
            }
            composable("settings") { SettingsScreen() }
            composable("event/{key}", arguments = listOf(navArgument("key") { type = NavType.StringType })) { e ->
                val k = Uri.decode(e.arguments?.getString("key") ?: "")
                // "show on map" goes to the one Map tab (never a second map screen stacked on top)
                DetailScreen(k, onBack = { nav.popBackStack() }, onShowOnMap = { key ->
                    Repo.events.value.firstOrNull { it.key == key }?.let { MapUi.requestFocus(it) }
                    if (nav.previousBackStackEntry?.destination?.route == "map") nav.popBackStack()
                    else nav.navigate("map") {
                        // don't restore an old Map-tab history (it may still have a details page on top)
                        popUpTo("list") { saveState = false }
                        launchSingleTop = true
                    }
                })
            }
        }
    }
}
