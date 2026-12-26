package com.tallyzero.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.tallyzero.app.core.sync.ForegroundRefresh
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.tallyzero.app.core.theme.TallyZeroTheme
import com.tallyzero.app.feature.auth.AuthSessionState
import com.tallyzero.app.feature.auth.AuthViewModel
import com.tallyzero.app.feature.auth.ForgotPasswordScreen
import com.tallyzero.app.feature.auth.LoginScreen
import com.tallyzero.app.feature.auth.RegisterScreen
import com.tallyzero.app.feature.auth.TwoFactorScreen
import com.tallyzero.app.feature.budget.BudgetViewModel
import com.tallyzero.app.feature.recurring.RecurringViewModel
import com.tallyzero.app.feature.reports.ReportsViewModel
import com.tallyzero.app.feature.settings.SettingsViewModel
import com.tallyzero.app.feature.shell.MainShellScreen
import com.tallyzero.app.feature.transactions.TransactionsViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as TallyZeroApplication).container
        setContent {
            TallyZeroRoot(container = container)
        }
    }
}

@Composable
private fun TallyZeroRoot(container: AppContainer) {
    val authViewModel: AuthViewModel = viewModel(
        factory = AuthViewModel.Factory(
            authRepository = container.authRepository,
            serverConfigStore = container.serverConfigStore,
            themePreferenceStore = container.themePreferenceStore,
        )
    )
    val uiState by authViewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(container) {
        container.sessionExpiredEvents.collect {
            authViewModel.onSessionExpiredFromNetwork()
        }
    }

    TallyZeroTheme(themeMode = uiState.themeMode) {
        when (val session = uiState.session) {
            AuthSessionState.Checking -> {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
            is AuthSessionState.TwoFactorRequired -> {
                TwoFactorScreen(
                    email = session.email,
                    uiState = uiState,
                    onVerify = authViewModel::verifyTwoFactor,
                    onBack = authViewModel::cancelTwoFactor,
                )
            }
            is AuthSessionState.SignedIn -> {
                LaunchedEffect(session.user.id) {
                    container.scheduleBackgroundSync()
                }
                val budgetViewModel: BudgetViewModel = viewModel(
                    factory = BudgetViewModel.Factory(
                        repository = container.budgetRepository,
                        activeMonthStore = container.activeMonthStore,
                        syncEngine = container.syncEngine,
                    )
                )
                val transactionsViewModel: TransactionsViewModel = viewModel(
                    factory = TransactionsViewModel.Factory(
                        repository = container.transactionsRepository,
                        activeMonthStore = container.activeMonthStore,
                        syncEngine = container.syncEngine,
                    )
                )
                val recurringViewModel: RecurringViewModel = viewModel(
                    factory = RecurringViewModel.Factory(
                        repository = container.recurringRepository,
                        activeMonthStore = container.activeMonthStore,
                        syncEngine = container.syncEngine,
                    )
                )
                val reportsViewModel: ReportsViewModel = viewModel(
                    factory = ReportsViewModel.Factory(
                        db = container.database,
                        activeMonthStore = container.activeMonthStore,
                        exportsRepository = container.exportsRepository,
                        syncEngine = container.syncEngine,
                    )
                )
                val settingsViewModel: SettingsViewModel = viewModel(
                    factory = SettingsViewModel.Factory(
                        db = container.database,
                        simpleFinApi = container.simpleFinApi,
                        authApi = container.authApi,
                        syncEngine = container.syncEngine,
                    )
                )
                val foregroundScope = rememberCoroutineScope()
                var lastForegroundRefreshMs by remember { mutableStateOf<Long?>(null) }
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    val now = System.currentTimeMillis()
                    val doSync = ForegroundRefresh.shouldRefresh(lastForegroundRefreshMs, now)
                    if (doSync) {
                        lastForegroundRefreshMs = now
                    }
                    foregroundScope.launch {
                        if (doSync) {
                            container.syncEngine.syncNow()
                        }
                        settingsViewModel.loadSimpleFinStatus()
                        budgetViewModel.refreshSimpleFinAvailable()
                    }
                }
                MainShellScreen(
                    budgetViewModel = budgetViewModel,
                    transactionsViewModel = transactionsViewModel,
                    recurringViewModel = recurringViewModel,
                    reportsViewModel = reportsViewModel,
                    exportsRepository = container.exportsRepository,
                    settingsViewModel = settingsViewModel,
                    user = session.user,
                    uiState = uiState,
                    onServerUrlChange = authViewModel::onServerUrlChanged,
                    onTestServer = authViewModel::testServerConnection,
                    onThemeModeChange = authViewModel::setThemeMode,
                    onSignOut = authViewModel::signOut,
                )
            }
            AuthSessionState.SignedOut -> {
                val navController = rememberNavController()
                NavHost(navController = navController, startDestination = "login") {
                    composable("login") {
                        LoginScreen(
                            uiState = uiState,
                            onServerUrlChange = authViewModel::onServerUrlChanged,
                            onTestServer = authViewModel::testServerConnection,
                            onSignIn = authViewModel::signIn,
                            onNavigateRegister = {
                                authViewModel.clearMessages()
                                navController.navigate("register")
                            },
                            onNavigateForgotPassword = {
                                authViewModel.clearMessages()
                                navController.navigate("forgot")
                            },
                        )
                    }
                    composable("register") {
                        RegisterScreen(
                            uiState = uiState,
                            onRegister = authViewModel::register,
                            onBack = {
                                authViewModel.clearMessages()
                                navController.popBackStack()
                            },
                        )
                    }
                    composable("forgot") {
                        ForgotPasswordScreen(
                            uiState = uiState,
                            onRequestReset = authViewModel::requestPasswordReset,
                            onConfirmReset = authViewModel::confirmPasswordReset,
                            onBack = {
                                authViewModel.clearMessages()
                                navController.popBackStack()
                            },
                        )
                    }
                }
            }
        }
    }
}
