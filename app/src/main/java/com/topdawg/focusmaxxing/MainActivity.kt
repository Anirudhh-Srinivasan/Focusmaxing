package com.topdawg.focusmaxxing

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.rememberNavController
import com.topdawg.focusmaxxing.data.AppContainer
import com.topdawg.focusmaxxing.navigation.NavGraph
import com.topdawg.focusmaxxing.screens.SignInScreen
import com.topdawg.focusmaxxing.screens.UsernameScreen
import com.topdawg.focusmaxxing.ui.theme.FocusmaxxingTheme
import com.topdawg.focusmaxxing.viewmodels.AuthDestination
import com.topdawg.focusmaxxing.viewmodels.AuthViewModel
import com.topdawg.focusmaxxing.viewmodels.AuthViewModelFactory
import com.topdawg.focusmaxxing.viewmodels.FriendsViewModel
import com.topdawg.focusmaxxing.viewmodels.FriendsViewModelFactory
import com.topdawg.focusmaxxing.viewmodels.HomeViewModel
import com.topdawg.focusmaxxing.viewmodels.HomeViewModelFactory
import com.topdawg.focusmaxxing.viewmodels.LobbyViewModel
import com.topdawg.focusmaxxing.viewmodels.LobbyViewModelFactory
import com.topdawg.focusmaxxing.solo.SoloViewModel
import com.topdawg.focusmaxxing.viewmodels.SoloViewModelFactory
import com.topdawg.focusmaxxing.solo.SoloCheckpointAlarm

class MainActivity : ComponentActivity() {
    private lateinit var container: AppContainer
    private var soloViewModel: SoloViewModel? = null
    private var checkpointLaunch by mutableStateOf(false)
    companion object { const val EXTRA_OPEN_CHECKPOINT = "open_solo_checkpoint" }
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        checkpointLaunch = intent.getBooleanExtra(EXTRA_OPEN_CHECKPOINT, false)
        container = (application as FocusmaxxingApplication).container
        setContent {
            FocusmaxxingTheme {
                // Paint the app background behind the transparent system bars and keep all
                // screens clear of a side display cutout / side navigation bar (landscape).
                // Top and bottom insets are applied by the top bars and each screen itself.
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                        if (container.configurationError != null) {
                            Text("BUILD CONFIGURATION\n\n${container.configurationError}", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.error)
                        } else {
                        val authViewModel: AuthViewModel = viewModel(factory = AuthViewModelFactory(container))
                        val authState by authViewModel.uiState.collectAsState()
                        when (authState.destination) {
                            AuthDestination.LOADING -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                            AuthDestination.SIGN_IN -> SignInScreen(authViewModel)
                            AuthDestination.USERNAME -> UsernameScreen(authViewModel)
                            AuthDestination.HOME -> {
                                val uid = authState.profile?.uid.orEmpty()
                                key(uid) {
                                val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() } }
                                DisposableEffect(owner) { onDispose { soloViewModel = null; owner.viewModelStore.clear() } }
                                val navController = rememberNavController()
                                val homeViewModel: HomeViewModel = viewModel(viewModelStoreOwner = owner, key = "home_$uid", factory = HomeViewModelFactory(container))
                                val lobbyViewModel: LobbyViewModel = viewModel(viewModelStoreOwner = owner, key = "lobby_$uid", factory = LobbyViewModelFactory(container))
                                val friendsViewModel: FriendsViewModel = viewModel(viewModelStoreOwner = owner, key = "friends_$uid", factory = FriendsViewModelFactory(container))
                                val solo: SoloViewModel = viewModel(viewModelStoreOwner = owner, key = "solo_$uid", factory = SoloViewModelFactory(container))
                                soloViewModel = solo
                                Column(Modifier.fillMaxSize().then(if (container.demoMode) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)) else Modifier)) {
                                if (container.demoMode) Text("DEMO · local data / simulated recall / no ranked RP", Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.tertiary)
                                NavGraph(navController, homeViewModel, lobbyViewModel, friendsViewModel, authViewModel, solo, container.auth.isGuest, checkpointLaunch) {
                                    checkpointLaunch = false
                                }
                                }
                                }
                            }
                        }
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        SoloCheckpointAlarm.setAppForeground(false)
        soloViewModel?.onAppBackgrounded()
        super.onStop()
    }

    override fun onPause() {
        SoloCheckpointAlarm.setAppForeground(false)
        soloViewModel?.onAppBackgrounded()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        SoloCheckpointAlarm.setAppForeground(true)
        soloViewModel?.onAppForegrounded()
    }

    override fun onStart() {
        super.onStart()
        SoloCheckpointAlarm.setAppForeground(true)
        soloViewModel?.onAppForegrounded()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_CHECKPOINT, false)) checkpointLaunch = true
    }
}
