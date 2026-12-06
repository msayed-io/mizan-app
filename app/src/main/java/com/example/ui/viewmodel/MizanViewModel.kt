package com.example.ui.viewmodel

import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.common.NetworkInfoProvider
import com.example.core.common.PermissionHelper
import com.example.core.common.Resource
import com.example.core.model.AppState
import com.example.core.model.AppUsageItem
import com.example.core.model.DeviceProfile
import com.example.core.model.QuotaInfo
import com.example.data.datasource.AndroidNetworkStatsDataSource
import com.example.data.local.DevicePreferencesDataSource
import com.example.data.repository.MizanRepositoryImpl
import com.example.feature.home.DayUsage
import com.example.feature.home.HomeTab
import com.example.feature.home.HomeUiState
import com.example.feature.setup.SetupUiState
import com.example.service.QuotaVpnService
import com.example.service.UsageTrackingService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.max

class MizanViewModel(
    private val context: Context,
    val repository: MizanRepositoryImpl = MizanRepositoryImpl(context)
) : ViewModel() {

    private val networkStatsDataSource = AndroidNetworkStatsDataSource(context)
    private val preferences = DevicePreferencesDataSource(context)

    private val _appState = MutableStateFlow<AppState>(AppState.SessionRestoring)
    val appState: StateFlow<AppState> = _appState.asStateFlow()

    private val _homeUiState = MutableStateFlow(HomeUiState())
    val homeUiState: StateFlow<HomeUiState> = _homeUiState.asStateFlow()

    private val _setupUiState = MutableStateFlow(SetupUiState())
    val setupUiState: StateFlow<SetupUiState> = _setupUiState.asStateFlow()

    private val _isVpnConsentGranted = MutableStateFlow(false)
    val isVpnConsentGranted: StateFlow<Boolean> = _isVpnConsentGranted.asStateFlow()

    private val _isDeviceAdminActive = MutableStateFlow(false)
    val isDeviceAdminActive: StateFlow<Boolean> = _isDeviceAdminActive.asStateFlow()

    private val _hasUsagePermission = MutableStateFlow(false)
    val hasUsagePermission: StateFlow<Boolean> = _hasUsagePermission.asStateFlow()

    private var pendingInviteToken: String? = null
    private var isProcessingPendingInvite = false

    init {
        checkPermissions()
        restoreSessionAndProfile()
        observeUsageData()
        observeVpnAndAdminStates()
    }

    fun checkPermissions() {
        val permState = PermissionHelper.checkAllPermissions(context)
        _hasUsagePermission.value = permState.hasUsageAccess
        _homeUiState.update { it.copy(permissionsState = permState) }
    }

    fun restoreSessionAndProfile() {
        viewModelScope.launch {
            _appState.value = AppState.SessionRestoring
            val token = repository.authRepository.getValidAccessToken()
            val userId = repository.authRepository.getUserId()

            if (token == null || userId == null) {
                _appState.value = AppState.SignedOut
                return@launch
            }

            if (acceptPendingInviteIfReady()) return@launch

            val savedName = repository.authRepository.getUserDisplayName() ?: "عضو العائلة"
            val savedEmail = repository.authRepository.getUserEmail() ?: ""
            val savedPhoto = repository.authRepository.getUserPhotoUrl() ?: ""

            preferences.deviceProfileFlow.collectLatest { profile ->
                if (profile == null) {
                    val membership = repository.authRepository.fetchHouseholdMembershipResult()
                    when {
                        !membership.requestSucceeded -> {
                            _appState.value = AppState.NetworkError("تعذر التحقق من عضوية الحساب، حاول مرة أخرى")
                        }
                        membership.householdId != null -> completeDeviceRegistration(membership.householdId)
                        else -> _appState.value = AppState.WaitingForInvite
                    }
                } else {
                    _homeUiState.update {
                        it.copy(
                            userName = savedName,
                            userEmail = savedEmail,
                            userPhotoUrl = savedPhoto,
                            householdId = profile.householdId,
                            deviceModel = profile.deviceModel,
                            quotaGb = profile.quotaLimitGb,
                            isVpnConsentGranted = profile.isVpnEnforcementEnabled,
                            isDeviceAdminActive = profile.isDeviceAdminActive
                        )
                    }
                    if (profile.isActive) {
                        // Keep the monitor alive after process recreation so a
                        // dashboard policy change can be received and enforced.
                        UsageTrackingService.start(context)
                    }
                    checkPermissionsAndEnforcement(profile)
                }
            }
        }
    }

    fun signInWithGoogle(
        idToken: String,
        rawNonce: String? = null,
        displayName: String? = null,
        photoUrl: String? = null
    ) {
        if (_appState.value is AppState.SigningIn) return
        viewModelScope.launch {
            _appState.value = AppState.SigningIn
            val authResult = repository.authRepository.signInWithGoogleIdToken(
                idToken = idToken,
                rawNonce = rawNonce,
                displayName = displayName,
                photoUrl = photoUrl
            )
            if (authResult.success) {
                if (acceptPendingInviteIfReady()) return@launch

                val resolvedName = displayName ?: repository.authRepository.getUserDisplayName() ?: "عضو العائلة"
                val resolvedEmail = repository.authRepository.getUserEmail() ?: ""
                val resolvedPhoto = photoUrl ?: repository.authRepository.getUserPhotoUrl() ?: ""
                _homeUiState.update {
                    it.copy(
                        userName = resolvedName,
                        userEmail = resolvedEmail,
                        userPhotoUrl = resolvedPhoto
                    )
                }
                val membership = repository.authRepository.fetchHouseholdMembershipResult()
                when {
                    !membership.requestSucceeded -> {
                        _appState.value = AppState.NetworkError("تم تسجيل الحساب، لكن تعذر التحقق من عضويته. اضغط إعادة المحاولة")
                    }
                    membership.householdId != null -> completeDeviceRegistration(membership.householdId)
                    else -> _appState.value = AppState.WaitingForInvite
                }
            } else {
                _appState.value = AppState.AuthError(
                    authResult.errorMessage ?: "فشل تسجيل الدخول باستخدام Google أو التحقق من الجلسة"
                )
            }
        }
    }

    fun onSignInCancelled() {
        if (_appState.value is AppState.SigningIn || _appState.value is AppState.SessionRestoring) {
            _appState.value = AppState.SignedOut
        }
    }

    fun onSignInError(errorMessage: String) {
        _appState.value = AppState.AuthError(errorMessage)
    }

    fun handleDeepLinkInvite(token: String) {
        val normalizedToken = token.trim()
        if (normalizedToken.isBlank()) return
        pendingInviteToken = normalizedToken
        viewModelScope.launch {
            acceptPendingInviteIfReady()
        }
    }

    private suspend fun acceptPendingInviteIfReady(): Boolean {
        val token = pendingInviteToken ?: return false
        if (isProcessingPendingInvite) return true
        if (repository.authRepository.getValidAccessToken().isNullOrBlank()) return false

        isProcessingPendingInvite = true
        try {
            _appState.value = AppState.JoiningHousehold
            val success = repository.authRepository.acceptInvite(token)
            pendingInviteToken = null
            if (success) {
                val membership = repository.authRepository.fetchHouseholdMembershipResult()
                when {
                    !membership.requestSucceeded -> {
                        _appState.value = AppState.NetworkError("تم قبول الدعوة، لكن تعذر التحقق من عضوية الحساب")
                    }
                    membership.householdId != null -> completeDeviceRegistration(membership.householdId)
                    else -> _appState.value = AppState.InviteError("تم قبول الدعوة ولكن فشل العثور على المنزل")
                }
            } else {
                _appState.value = AppState.InviteError("رابط الدعوة غير صالح أو منتهي الصلاحية")
            }
            return true
        } finally {
            isProcessingPendingInvite = false
        }
    }

    private suspend fun completeDeviceRegistration(householdId: String) {
        _appState.value = AppState.DeviceLinking
        val userId = repository.authRepository.getUserId() ?: return

        val deviceId = MizanRepositoryImpl.getAccountScopedDeviceKey(context, userId)
        val model = Build.MODEL ?: "Android Device"
        val manufacturer = Build.MANUFACTURER ?: "Unknown"
        val osVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

        val networkDetails = NetworkInfoProvider.getConnectedNetworkDetails(context)
        val detectedSsid = if (networkDetails.isWifi && networkDetails.ssid.isNotBlank()) {
            networkDetails.ssid
        } else {
            ""
        }

        val profile = DeviceProfile(
            deviceKey = deviceId,
            userId = userId,
            householdId = householdId,
            deviceModel = model,
            manufacturer = manufacturer,
            osVersion = osVersion,
            homeSsid = detectedSsid,
            quotaLimitGb = 0f,
            currentUsageGb = 0f,
            isBlocked = false,
            isActive = true
        )

        val success = repository.saveDeviceProfile(profile)
        if (success) {
            UsageTrackingService.start(context)
            refreshUsage()
        } else {
            val status = repository.lastDeviceUpsertStatus
            val message = when (status) {
                401, 403 -> "انتهت جلسة الدخول أو لا يملك الحساب صلاحية ربط الجهاز. سجّل الدخول مرة أخرى ثم أعد المحاولة"
                409 -> "هذا الجهاز مرتبط بحساب آخر على خادم Mizan"
                0 -> "تعذر الوصول إلى خادم Mizan. تحقق من اتصال الإنترنت ثم أعد المحاولة"
                else -> "رفض خادم Mizan ربط الجهاز${status?.let { " (HTTP $it)" } ?: ""}. أعد المحاولة بعد التأكد من الحساب ورابط الدعوة"
            }
            _appState.value = AppState.NetworkError(message)
        }
    }

    private fun observeUsageData() {
        viewModelScope.launch {
            combine(
                repository.getQuotaInfo(),
                repository.getTopConsumingApps(),
                repository.getDailyUsageTrend(),
                preferences.deviceProfileFlow,
                preferences.remoteEnforceVpnBlockFlow
            ) { quotaRes, appsRes, trend, profile, enforceVpnBlock ->
                if (profile == null) return@combine

                val permState = PermissionHelper.checkAllPermissions(context)
                _hasUsagePermission.value = permState.hasUsageAccess
                val networkDetails = NetworkInfoProvider.getConnectedNetworkDetails(context)

                val quota = when (quotaRes) {
                    is Resource.Success -> quotaRes.data
                    else -> QuotaInfo(
                        usedGigabytes = profile.currentUsageGb,
                        totalGigabytes = profile.quotaLimitGb,
                        remainingGigabytes = max(0f, profile.quotaLimitGb - profile.currentUsageGb),
                        usagePercentage = if (profile.quotaLimitGb > 0f) {
                            ((profile.currentUsageGb / profile.quotaLimitGb) * 100).toInt().coerceIn(0, 100)
                        } else 0
                    )
                }

                val realApps = when (appsRes) {
                    is Resource.Success -> appsRes.data
                    else -> emptyList()
                }

                _homeUiState.update { current ->
                    current.copy(
                        userName = current.userName.ifBlank { "عضو العائلة" },
                        usedGb = quota.usedGigabytes,
                        quotaGb = quota.totalGigabytes,
                        remainingGb = quota.remainingGigabytes,
                        percentage = quota.usagePercentage,
                        networkSsid = networkDetails.ssid,
                        connectionStatus = when {
                            !networkDetails.isConnected -> "غير متصل بالإنترنت"
                            networkDetails.isWifi && networkDetails.ssid.startsWith("غير متاح") -> "متصل بـWi‑Fi — تعذر التحقق من اسم الشبكة"
                            networkDetails.isWifi -> "متصل: ${networkDetails.ssid}"
                            networkDetails.isCellular -> "متصل ببيانات الهاتف"
                            else -> "متصل بالإنترنت"
                        },
                        networkDetails = networkDetails,
                        permissionsState = permState,
                        dailyAverageGb = quota.dailyAverageGb,
                        dailyTrend = if (trend.isNotEmpty()) trend else current.dailyTrend,
                        appUsage = realApps
                    )
                }

                val isTargetNetwork = NetworkInfoProvider.matchesTargetNetwork(
                    details = networkDetails,
                    targetSsid = preferences.targetSsidFlow.first(),
                    targetBssid = preferences.targetBssidFlow.first(),
                    legacyHomeBssid = preferences.homeBssidFlow.first(),
                    fallbackSsid = profile.homeSsid
                )
                val isExhausted = isTargetNetwork && (profile.isBlocked || (enforceVpnBlock && quota.usedGigabytes >= quota.totalGigabytes && quota.totalGigabytes > 0f))
                if (isExhausted) {
                    _appState.value = AppState.QuotaExhausted(
                        reason = if (profile.isBlocked) "تم إيقاف الاتصال من قبل إدارة الشبكة" else "اكتملت حصتك الشهرية المحددة"
                    )
                    if (profile.isVpnEnforcementEnabled && QuotaVpnService.isVpnPrepared(context)) {
                        QuotaVpnService.start(context)
                    }
                } else {
                    _appState.value = AppState.Ready(
                        quotaInfo = quota,
                        topApps = realApps,
                        dailyTrend = trend,
                        networkDetails = networkDetails
                    )
                    QuotaVpnService.stop(context)
                }
            }.collectLatest {}
        }
    }

    private fun observeVpnAndAdminStates() {
        viewModelScope.launch {
            preferences.isVpnConsentFlow.collect { _isVpnConsentGranted.value = it }
        }
    }

    fun refreshUsage() {
        checkPermissions()
        viewModelScope.launch {
            val details = NetworkInfoProvider.getConnectedNetworkDetails(context)
            val permState = PermissionHelper.checkAllPermissions(context)
            _homeUiState.update {
                it.copy(
                    networkSsid = details.ssid,
                    connectionStatus = if (details.isConnected) "متصل بشبكة ${details.ssid}" else "غير متصل",
                    networkDetails = details,
                    permissionsState = permState
                )
            }
            repository.recordUsageSnapshot()
            repository.syncWithRemote()
        }
    }

    fun onTabSelected(tab: HomeTab) {
        _homeUiState.update { it.copy(selectedTab = tab) }
    }

    fun onShowNetworkDetails(show: Boolean) {
        if (show) refreshUsage()
        _homeUiState.update { it.copy(showNetworkDetailsSheet = show) }
    }

    fun onShowPermissionsHub(show: Boolean) {
        if (show) checkPermissions()
        _homeUiState.update { it.copy(showPermissionsSheet = show) }
    }

    fun onShowProfileSheet(show: Boolean) {
        _homeUiState.update { it.copy(showProfileSheet = show) }
    }

    fun updateQuotaLimit(quotaGb: Float) {
        viewModelScope.launch {
            preferences.updateQuotaLimit(quotaGb)
            _homeUiState.update {
                val remaining = max(0f, quotaGb - it.usedGb)
                val pct = if (quotaGb > 0f) ((it.usedGb / quotaGb) * 100).toInt().coerceIn(0, 100) else 0
                it.copy(quotaGb = quotaGb, remainingGb = remaining, percentage = pct)
            }
        }
    }

    fun openUsageAccessSettings(context: Context) {
        try {
            val intent = PermissionHelper.createUsageAccessIntent()
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    fun openBatteryOptimizationSettings(context: Context) {
        try {
            val intent = PermissionHelper.createBatteryOptimizationIntent(context)
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    fun openOverlaySettings(context: Context) {
        try {
            val intent = PermissionHelper.createOverlayPermissionIntent(context)
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    fun lockCurrentHomeRouter(bssid: String, ssid: String) {
        viewModelScope.launch {
            if (bssid.isNotBlank()) {
                preferences.setHomeBssid(bssid)
            }
            refreshUsage()
        }
    }

    fun setVpnConsentGranted(granted: Boolean) {
        viewModelScope.launch {
            preferences.setVpnConsent(granted)
            _isVpnConsentGranted.value = granted
            if (!granted) {
                QuotaVpnService.stop(context)
            }
            checkPermissions()
            UsageTrackingService.refreshNow(context)
        }
    }

    fun setDeviceAdminEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setDeviceAdminEnabled(enabled)
            _isDeviceAdminActive.value = enabled
            checkPermissions()
        }
    }

    fun checkPermissionsAndEnforcement(profile: DeviceProfile) {
        // AppState is decided by observeUsageData after matching the current
        // network against Target Wi-Fi. Never show a global blocked screen
        // merely because the cached policy is blocked on another network.
        if (profile.isActive) {
            UsageTrackingService.start(context)
        }
    }

    fun unlinkDevice() {
        viewModelScope.launch {
            UsageTrackingService.stop(context)
            QuotaVpnService.stop(context)
            repository.clearProfile()
            _appState.value = AppState.SignedOut
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MizanViewModel(context.applicationContext) as T
        }
    }
}
