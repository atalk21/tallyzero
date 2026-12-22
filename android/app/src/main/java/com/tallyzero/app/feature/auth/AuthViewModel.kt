package com.tallyzero.app.feature.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tallyzero.app.core.config.ServerConfigStore
import com.tallyzero.app.core.config.ServerUrlValidator
import com.tallyzero.app.core.config.UrlValidationResult
import com.tallyzero.app.core.network.UserDto
import com.tallyzero.app.core.theme.ThemeMode
import com.tallyzero.app.core.theme.ThemePreferenceStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface AuthSessionState {
    data object Checking : AuthSessionState
    data object SignedOut : AuthSessionState
    data class TwoFactorRequired(val email: String, val mfaToken: String) : AuthSessionState
    data class SignedIn(val user: UserDto) : AuthSessionState
}

sealed interface HealthStatusUi {
    data object Idle : HealthStatusUi
    data object Checking : HealthStatusUi
    data class Connected(val summary: String) : HealthStatusUi
    data class Failed(val message: String) : HealthStatusUi
}

data class AuthUiState(
    val session: AuthSessionState = AuthSessionState.Checking,
    val serverUrlInput: String = ServerUrlValidator.DEFAULT_SERVER_URL,
    val activeServerUrl: String = ServerUrlValidator.DEFAULT_SERVER_URL,
    val healthStatus: HealthStatusUi = HealthStatusUi.Idle,
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val infoMessage: String? = null,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
)

class AuthViewModel(
    private val authRepository: AuthRepository,
    private val serverConfigStore: ServerConfigStore,
    private val themePreferenceStore: ThemePreferenceStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            themePreferenceStore.themeModeFlow.collect { mode ->
                _uiState.update { it.copy(themeMode = mode) }
            }
        }
        viewModelScope.launch {
            val savedUrl = serverConfigStore.loadInitial()
            _uiState.update {
                it.copy(serverUrlInput = savedUrl, activeServerUrl = savedUrl)
            }
            val restoredUser = authRepository.restoreSession()
            _uiState.update {
                it.copy(
                    session = if (restoredUser != null) {
                        AuthSessionState.SignedIn(restoredUser)
                    } else {
                        AuthSessionState.SignedOut
                    }
                )
            }
        }
    }

    fun onServerUrlChanged(value: String) {
        _uiState.update {
            it.copy(
                serverUrlInput = value,
                healthStatus = HealthStatusUi.Idle,
                errorMessage = null,
            )
        }
    }

    fun testServerConnection() {
        val rawUrl = _uiState.value.serverUrlInput
        viewModelScope.launch {
            _uiState.update { it.copy(healthStatus = HealthStatusUi.Checking, errorMessage = null) }
            when (val outcome = authRepository.checkHealth(rawUrl)) {
                is HealthCheckOutcome.Healthy -> {
                    val normalized = serverConfigStore.currentBaseUrl()
                    val ver = outcome.health.version.takeIf { it.isNotBlank() }?.let { " v$it" } ?: ""
                    _uiState.update {
                        it.copy(
                            serverUrlInput = normalized,
                            activeServerUrl = normalized,
                            healthStatus = HealthStatusUi.Connected("Connected to ${outcome.health.app}$ver"),
                        )
                    }
                }
                is HealthCheckOutcome.Unhealthy -> {
                    _uiState.update {
                        it.copy(healthStatus = HealthStatusUi.Failed(outcome.message))
                    }
                }
            }
        }
    }

    fun signIn(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Enter your email and password.") }
            return
        }
        viewModelScope.launch {
            val urlValidation = authRepository.updateServerUrl(_uiState.value.serverUrlInput)
            if (urlValidation is UrlValidationResult.Invalid) {
                _uiState.update { it.copy(errorMessage = urlValidation.message) }
                return@launch
            }
            val normalized = (urlValidation as UrlValidationResult.Valid).normalizedUrl
            _uiState.update {
                it.copy(
                    isBusy = true,
                    errorMessage = null,
                    infoMessage = null,
                    serverUrlInput = normalized,
                    activeServerUrl = normalized,
                )
            }
            when (val outcome = authRepository.login(email, password)) {
                is LoginOutcome.Authenticated -> _uiState.update {
                    it.copy(isBusy = false, session = AuthSessionState.SignedIn(outcome.user))
                }
                is LoginOutcome.TwoFactorRequired -> _uiState.update {
                    it.copy(
                        isBusy = false,
                        session = AuthSessionState.TwoFactorRequired(
                            email = email.trim(),
                            mfaToken = outcome.mfaToken,
                        ),
                    )
                }
                is LoginOutcome.Error -> _uiState.update {
                    it.copy(isBusy = false, errorMessage = outcome.message)
                }
            }
        }
    }

    fun verifyTwoFactor(code: String) {
        val current = _uiState.value.session as? AuthSessionState.TwoFactorRequired ?: return
        if (code.trim().length < 6) {
            _uiState.update { it.copy(errorMessage = "Enter a 6-digit authenticator code or recovery code.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            when (val outcome = authRepository.verifyTwoFactor(current.mfaToken, code)) {
                is LoginOutcome.Authenticated -> _uiState.update {
                    it.copy(isBusy = false, session = AuthSessionState.SignedIn(outcome.user))
                }
                is LoginOutcome.Error -> _uiState.update {
                    it.copy(isBusy = false, errorMessage = outcome.message)
                }
                is LoginOutcome.TwoFactorRequired -> _uiState.update {
                    it.copy(isBusy = false, errorMessage = "Additional verification required.")
                }
            }
        }
    }

    fun cancelTwoFactor() {
        _uiState.update {
            it.copy(
                session = AuthSessionState.SignedOut,
                errorMessage = null,
                infoMessage = null,
            )
        }
    }

    fun register(displayName: String, email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Email and password are required.") }
            return
        }
        viewModelScope.launch {
            val urlValidation = authRepository.updateServerUrl(_uiState.value.serverUrlInput)
            if (urlValidation is UrlValidationResult.Invalid) {
                _uiState.update { it.copy(errorMessage = urlValidation.message) }
                return@launch
            }
            val normalized = (urlValidation as UrlValidationResult.Valid).normalizedUrl
            _uiState.update {
                it.copy(
                    isBusy = true,
                    errorMessage = null,
                    infoMessage = null,
                    serverUrlInput = normalized,
                    activeServerUrl = normalized,
                )
            }
            when (val outcome = authRepository.register(email, password, displayName)) {
                is LoginOutcome.Authenticated -> _uiState.update {
                    it.copy(isBusy = false, session = AuthSessionState.SignedIn(outcome.user))
                }
                is LoginOutcome.Error -> _uiState.update {
                    it.copy(isBusy = false, errorMessage = outcome.message)
                }
                is LoginOutcome.TwoFactorRequired -> _uiState.update {
                    it.copy(isBusy = false, session = AuthSessionState.SignedOut)
                }
            }
        }
    }

    fun requestPasswordReset(email: String) {
        if (email.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Enter the email address for your account.") }
            return
        }
        viewModelScope.launch {
            val urlValidation = authRepository.updateServerUrl(_uiState.value.serverUrlInput)
            if (urlValidation is UrlValidationResult.Invalid) {
                _uiState.update { it.copy(errorMessage = urlValidation.message) }
                return@launch
            }
            _uiState.update { it.copy(isBusy = true, errorMessage = null, infoMessage = null) }
            when (val outcome = authRepository.requestPasswordReset(email)) {
                is SimpleOutcome.Success -> _uiState.update {
                    it.copy(isBusy = false, infoMessage = outcome.message)
                }
                is SimpleOutcome.Error -> _uiState.update {
                    it.copy(isBusy = false, errorMessage = outcome.message)
                }
            }
        }
    }

    fun confirmPasswordReset(token: String, newPassword: String) {
        if (token.isBlank() || newPassword.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Enter both the reset token and a new password.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null, infoMessage = null) }
            when (val outcome = authRepository.confirmPasswordReset(token, newPassword)) {
                is SimpleOutcome.Success -> _uiState.update {
                    it.copy(isBusy = false, infoMessage = outcome.message)
                }
                is SimpleOutcome.Error -> _uiState.update {
                    it.copy(isBusy = false, errorMessage = outcome.message)
                }
            }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            authRepository.logout()
            _uiState.update {
                it.copy(
                    isBusy = false,
                    session = AuthSessionState.SignedOut,
                    infoMessage = null,
                    errorMessage = null,
                )
            }
        }
    }

    fun onSessionExpiredFromNetwork() {
        _uiState.update {
            it.copy(
                isBusy = false,
                session = AuthSessionState.SignedOut,
                errorMessage = "Your session expired. Please sign in again.",
            )
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            themePreferenceStore.setThemeMode(mode)
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(errorMessage = null, infoMessage = null) }
    }

    class Factory(
        private val authRepository: AuthRepository,
        private val serverConfigStore: ServerConfigStore,
        private val themePreferenceStore: ThemePreferenceStore,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AuthViewModel(authRepository, serverConfigStore, themePreferenceStore) as T
        }
    }
}
