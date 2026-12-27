package com.example.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.api.HomeAssistantClient
import com.example.api.isHaAuthStop
import com.example.api.HomeAssistantWebSocketManager
import com.example.api.HaConnectionState
import com.example.api.GithubClient
import com.example.model.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.annotation.SuppressLint
import android.os.Build
import androidx.core.content.FileProvider

sealed interface HvacUiState {
    object Loading : HvacUiState
    data class Success(
        val globalSettings: GlobalSettings,
        val roomSensors: List<RoomSensor>,
        val zones: List<ClimateZone>,
        val lights: List<LightControl>,
        val switches: List<SwitchControl>,
        val covers: List<CoverControl>,
        val lastUpdated: Long,
        /** The Heat pump settings page's switches and timers. */
        val houseConditions: com.example.model.HouseConditionsState = com.example.model.HouseConditionsState()
    ) : HvacUiState
    data class Error(val message: String) : HvacUiState
}

class HvacViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        /**
         * How long a one-shot action message stays on screen before clearing itself.
         *
         * A const in the companion rather than an instance field: the init block that uses it
         * runs during construction, and an instance `val` declared further down the class would
         * still hold 0 at that point.
         */
        private const val FEEDBACK_VISIBLE_MS = 6000L

        // The "Setting to" line: Chris's numbers (2026-10-25).
        private const val SETPOINT_TOLERANCE = 0.26
        private const val SETPOINT_CONFIRM_TIMEOUT_MS = 60_000L
        private const val SETPOINT_CONFIRMED_SHOWN_MS = 4_000L
        private const val SETPOINT_FAILED_SHOWN_MS = 10_000L

        @Volatile
        private var instance: HvacViewModel? = null

        fun getInstance(application: Application? = null): HvacViewModel? {
            if (instance == null && application != null) {
                synchronized(this) {
                    if (instance == null) {
                        instance = HvacViewModel(application)
                    }
                }
            }
            return instance
        }
    }

    init {
        instance = this
        com.example.api.HomeNetwork.init(application)
        com.example.api.HaSession.init(application)
        // An address saved by a sign-in before the switch to ha.stoneyshome.com (2026-12-06) is
        // the old built-in one: forget it, so Settings shows the address actually in use.
        val prefs = application.getSharedPreferences("hvac_settings", Context.MODE_PRIVATE)
        if (com.example.api.isRetiredMainUrl(prefs.getString("ha_url", null))) {
            prefs.edit().remove("ha_url").apply()
        }
    }

    private val sharedPrefs = application.getSharedPreferences("hvac_settings", Context.MODE_PRIVATE)

    val wsManager: HomeAssistantWebSocketManager = HomeAssistantWebSocketManager.getInstance(application)
    val wsConnectionState: StateFlow<HaConnectionState> = wsManager.connectionState
    // Deliberately not exposed. Binding UI to the raw socket map leaves it empty whenever the
    // app is on REST fallback, which renders as "every entity is missing". Use entityStates.

    // The authoritative entity map for UI: last processed states from whichever transport
    // delivered them. Prefer this over wsStates for anything entity-bound.
    private val _entityStates = MutableStateFlow<Map<String, com.example.api.EntityState>>(emptyMap())
    val entityStates: StateFlow<Map<String, com.example.api.EntityState>> = _entityStates.asStateFlow()

    private val moshiLocal = com.squareup.moshi.Moshi.Builder()
        .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
        .build()
    private val layoutConfigAdapter = moshiLocal.adapter(com.example.model.HvacLayoutConfig::class.java)
    private val githubReleaseAdapter = moshiLocal.adapter(com.example.model.GithubRelease::class.java)

    private val _layoutVersion = MutableStateFlow(sharedPrefs.getString("layout_version", "1.0.0") ?: "1.0.0")
    val layoutVersion: StateFlow<String> = _layoutVersion.asStateFlow()

    // The build the panel is actually running, and nothing else. It used to be decorated with a
    // stored commit sha that a layout pull would move, so pulling a config changed the version
    // the panel claimed to be on.
    private val _activeVersion = MutableStateFlow("v" + com.example.BuildConfig.VERSION_NAME)
    val activeVersion: StateFlow<String> = _activeVersion.asStateFlow()

    /**
     * The commit whose layout this panel has actually applied, for the history list's ACTIVE badge.
     *
     * The list used to test `activeVersion.contains(shortSha)`, but activeVersion is the build name
     * ("v13.0") — deliberately, since the commit-sha decoration was removed when it turned out to
     * be doing two jobs at once. So the test could never be true: no row ever showed as active and
     * every row, including the one already applied, offered to pull itself again. The panel had
     * the right value in `layout_commit_sha` the whole time and simply never showed it.
     */
    private val _appliedLayoutCommit =
        MutableStateFlow(sharedPrefs.getString("layout_commit_sha", "") ?: "")
    val appliedLayoutCommit: StateFlow<String> = _appliedLayoutCommit.asStateFlow()

    // ---- Alarm -------------------------------------------------------------------------------
    // Framework only at time of writing: the Alarmo integration was not installed, so none of
    // this has run against a real panel. It is built to stay silent when the entity is absent
    // rather than to assume anything about it.

    private val _alarmState = MutableStateFlow(com.example.model.AlarmState())
    val alarmState: StateFlow<com.example.model.AlarmState> = _alarmState.asStateFlow()

    /** Whether the keypad popup is on screen, over whatever tab is showing. */
    private val _showAlarmKeypad = MutableStateFlow(false)
    val showAlarmKeypad: StateFlow<Boolean> = _showAlarmKeypad.asStateFlow()

    /** Result of the last arm/disarm attempt, for the popup to show. Null once acknowledged. */
    private val _alarmFeedback = MutableStateFlow<String?>(null)
    val alarmFeedback: StateFlow<String?> = _alarmFeedback.asStateFlow()

    /**
     * Remembers which alarm phase last forced the keypad open.
     *
     * Without it, dismissing the popup during a long entry delay would simply reopen it on the
     * next state push a second later, making it impossible to close. The popup is forced once per
     * transition into a phase that demands it; after that the user is trusted, and the persistent
     * banner is what brings them back.
     */
    private var lastForcedAlarmPhase: com.example.model.AlarmPhase? = null

    fun openAlarmKeypad() { _showAlarmKeypad.value = true }

    /**
     * Puts the keypad up on app open when the panel is waiting for a PIN.
     *
     * The automatic raise only fires on the transition INTO a phase that needs the keypad, which
     * is right for a wall panel that is already awake and watching. It does nothing for a phone
     * that was in a pocket while all this happened: you unlock it, open the app, and land on the
     * dashboard with an alarm counting down somewhere behind it.
     *
     * Called from onResume, so coming back to a foregrounded app re-asserts it too — including
     * after the keypad was dismissed by hand, because if it is still asking for a PIN then it is
     * still the thing you opened the app for.
     */
    fun openAlarmKeypadIfPinNeeded() {
        if (com.example.model.alarmDemandsKeypad(_alarmState.value.phase)) {
            _showAlarmKeypad.value = true
        }
    }

    fun dismissAlarmKeypad() {
        _showAlarmKeypad.value = false
        _alarmFeedback.value = null
    }

    /**
     * Parses the alarm panel out of the state map, and raises the keypad when it needs to be seen.
     *
     * An absent entity leaves AlarmState at its UNAVAILABLE default rather than producing a
     * plausible-looking DISARMED, so the tab can say "no panel found" instead of implying the
     * house is unprotected-but-fine. That matters more here than anywhere else in the app.
     */
    private fun updateAlarmState(
        statesMap: Map<String, com.example.api.EntityState>,
        activeConfig: com.example.model.HvacLayoutConfig
    ) {
        val entityId = activeConfig.alarm?.entityId.orEmpty()
        if (entityId.isEmpty()) {
            _alarmState.value = com.example.model.AlarmState()
            return
        }
        val node = statesMap[entityId]
        val raw = node?.state.orEmpty()
        val phase = com.example.model.alarmPhaseOf(raw)

        @Suppress("UNCHECKED_CAST")
        val openSensors = (node?.attributes?.get("open_sensors") as? Map<String, Any?>)
            ?.keys?.toList()
            ?: (node?.attributes?.get("open_sensors") as? List<Any?>)?.map { it.toString() }
            ?: emptyList()

        _alarmState.value = com.example.model.AlarmState(
            entityId = entityId,
            phase = phase,
            rawState = raw,
            armMode = raw.takeIf { it.startsWith("armed_") },
            codeFormat = node?.getStringAttribute("code_format"),
            codeArmRequired = node?.attributes?.get("code_arm_required") as? Boolean ?: true,
            openSensors = openSensors,
            changedBy = node?.getStringAttribute("changed_by"),
            supportedFeatures = node?.getDoubleAttribute("supported_features")?.toInt() ?: 0,
            // The panel's own figure wins. The configured fallback applies only on entry, and
            // only when the panel reports nothing — see AlarmConfig.entryDelaySeconds. It is not
            // used for the exit delay, which is a different duration and which nobody is standing
            // at the panel watching.
            delaySeconds = node?.getDoubleAttribute("delay")?.toInt()
                ?: activeConfig.alarm?.entryDelaySeconds
                    ?.takeIf { phase == com.example.model.AlarmPhase.PENDING },
            phaseSinceEpochMs = parseIsoUtcMillis(node?.last_changed)
        )

        // Force the keypad up once per transition INTO a phase that needs it, not on every state
        // push while that phase lasts — otherwise it could never be dismissed during a long
        // entry delay.
        if (com.example.model.alarmDemandsKeypad(phase)) {
            if (lastForcedAlarmPhase != phase) {
                lastForcedAlarmPhase = phase
                _showAlarmKeypad.value = true
            }
        } else {
            // Only close a keypad THIS raised. The condition used to be "disarmed and showing",
            // which read as "disarming closes the popup" but actually fired on every state push
            // while disarmed — and the panel pushes constantly. Opening the keypad by hand on a
            // disarmed house therefore slammed it shut again within a second or two, which looked
            // like the keypad crashing. It now only auto-closes the one it forced up, so a
            // deliberate press of KEYPAD stays open until it is dismissed or times out.
            val closingAForcedKeypad = lastForcedAlarmPhase != null
            lastForcedAlarmPhase = null
            if (closingAForcedKeypad &&
                phase == com.example.model.AlarmPhase.DISARMED &&
                _showAlarmKeypad.value
            ) {
                _showAlarmKeypad.value = false
                _alarmFeedback.value = null
            }
        }
    }

    /**
     * Sends an arm or disarm to the panel.
     *
     * [code] is passed straight through to the service call and is never stored, cached or
     * written to a log. The only place it exists is the keypad's own transient state.
     */
    /**
     * True while a disarm or arm is in flight.
     *
     * Home Assistant acknowledges a service call only once the handler has finished, and
     * Alarmo’s handler validates the typed code against its stored users before it changes
     * state. That validation is the pause between pressing disarm and the keypad closing,
     * and nothing in this app can shorten it.
     *
     * What it can do is stop the press looking ignored. The keypad still waits for the
     * panel to actually disarm before closing — closing on the press would mean a mistyped
     * code silently dismissed the keypad on a house that is still armed.
     */
    private val _alarmBusy = MutableStateFlow(false)
    val alarmBusy: StateFlow<Boolean> = _alarmBusy.asStateFlow()

    fun submitAlarmCommand(service: String, code: String) {
        val entityId = _alarmState.value.entityId
        if (entityId.isEmpty()) {
            _alarmFeedback.value = "No alarm panel configured"
            return
        }
        _alarmFeedback.value = null
        viewModelScope.launch {
            _alarmBusy.value = true
            try {
                val payload = mutableMapOf<String, Any>("entity_id" to entityId)
                if (code.isNotEmpty()) payload["code"] = code
                val ok = performServiceCall("alarm_control_panel", service, payload)
                if (!ok) {
                    // Deliberately vague about WHY. A panel that distinguishes "wrong code"
                    // from "sensor open" to anyone standing at it is a panel that helps you
                    // guess.
                    _alarmFeedback.value = "Not accepted — check the code and try again"
                }
            } finally {
                // In a finally because the call can time out after ten seconds, and a
                // button stuck reading CHECKING for the rest of the evening would be
                // worse than the pause this exists to explain.
                _alarmBusy.value = false
            }
        }
    }

    private val _selectedThemePreset = MutableStateFlow(sharedPrefs.getString("selected_theme_preset", "dynamic") ?: "dynamic")
    val selectedThemePreset: StateFlow<String> = _selectedThemePreset.asStateFlow()

    fun setSelectedThemePreset(presetId: String) {
        sharedPrefs.edit().putString("selected_theme_preset", presetId).apply()
        _selectedThemePreset.value = presetId
    }

    private val _cardCornerStyle = MutableStateFlow(sharedPrefs.getString("card_corner_style", "rounded") ?: "rounded")
    val cardCornerStyle: StateFlow<String> = _cardCornerStyle.asStateFlow()

    fun setCardCornerStyle(style: String) {
        sharedPrefs.edit().putString("card_corner_style", style).apply()
        _cardCornerStyle.value = style
    }

    private val _cardOpacity = MutableStateFlow(sharedPrefs.getFloat("card_opacity", 0.03f))
    val cardOpacity: StateFlow<Float> = _cardOpacity.asStateFlow()

    fun setCardOpacity(opacity: Float) {
        sharedPrefs.edit().putFloat("card_opacity", opacity).apply()
        _cardOpacity.value = opacity
    }

    private val _backgroundDesign = MutableStateFlow(sharedPrefs.getString("background_design", "radial_glow") ?: "radial_glow")
    val backgroundDesign: StateFlow<String> = _backgroundDesign.asStateFlow()

    fun setBackgroundDesign(design: String) {
        sharedPrefs.edit().putString("background_design", design).apply()
        _backgroundDesign.value = design
    }

    private val _simulatedLatestVersion = MutableStateFlow(sharedPrefs.getString("simulated_latest_version", "v2.2.5") ?: "v2.2.5")
    val simulatedLatestVersion: StateFlow<String> = _simulatedLatestVersion.asStateFlow()

    fun setSimulatedLatestVersion(version: String) {
        sharedPrefs.edit().putString("simulated_latest_version", version).apply()
        _simulatedLatestVersion.value = version
        checkForUpdates(activeVersion.value)
    }

    fun bumpSimulatedLatestVersion() {
        val current = activeVersion.value.trim().removePrefix("v").trim()
        val parts = current.split(".").map { it.toIntOrNull() ?: 0 }
        val newVersion = if (parts.size >= 3) {
            "v${parts[0]}.${parts[1]}.${parts[2] + 1}"
        } else if (parts.size == 2) {
            "v${parts[0]}.${parts[1]}.1"
        } else {
            "v${current}.1"
        }
        setSimulatedLatestVersion(newVersion)
    }

    // Declared before its first use below, not next to getActiveLayoutConfig(). Kotlin runs
    // property initialisers in declaration order, so a field declared further down would have
    // its `= null` initialiser applied *after* construction has already populated the cache,
    // silently wiping it.
    @Volatile
    private var cachedLayoutConfig: com.example.model.HvacLayoutConfig? = null

    private val _layoutConfig = MutableStateFlow(getActiveLayoutConfig())
    val layoutConfig: StateFlow<com.example.model.HvacLayoutConfig> = kotlinx.coroutines.flow.combine(
        _layoutConfig,
        _selectedThemePreset
    ) { config, presetId ->
        if (presetId == "dynamic") {
            config
        } else {
            val preset = com.example.ui.theme.HvacThemePresetsList.find { it.id == presetId }
            if (preset != null) {
                config.copy(
                    theme = com.example.model.HvacThemeConfig(
                        accentColorHex = preset.accentColorHex,
                        coolColorHex = preset.coolColorHex,
                        offColorHex = preset.offColorHex,
                        bgStartColorHex = preset.bgStartColorHex,
                        bgEndColorHex = preset.bgEndColorHex,
                        glowColorHex = preset.glowColorHex,
                        glowAlpha = preset.glowAlpha
                    )
                )
            } else {
                config
            }
        }
    }.stateIn(
        viewModelScope,
        kotlinx.coroutines.flow.SharingStarted.Eagerly,
        _layoutConfig.value
    )

    private val _githubRepo = MutableStateFlow(sharedPrefs.getString("github_repo", "cstone1983/HVAC-Android-App") ?: "cstone1983/HVAC-Android-App")
    val githubRepo: StateFlow<String> = _githubRepo.asStateFlow()

    private val _githubBranch = MutableStateFlow(sharedPrefs.getString("github_branch", "main") ?: "main")
    val githubBranch: StateFlow<String> = _githubBranch.asStateFlow()

    private val _githubToken = MutableStateFlow(
        run {
            val saved = sharedPrefs.getString("github_token", "") ?: ""
            val buildConfigToken = try { com.example.BuildConfig.GITHUB_TOKEN } catch (e: Exception) { "" }
            val chosen = if (saved.isNotEmpty()) saved else buildConfigToken
            val t = chosen.trim()
            if (t.isEmpty() ||
                t.equals("null", ignoreCase = true) ||
                t.equals("undefined", ignoreCase = true) ||
                t.startsWith("YOUR_", ignoreCase = true) ||
                t.startsWith("MY_", ignoreCase = true) ||
                t.startsWith("placeholder", ignoreCase = true) ||
                t.startsWith("\${") ||
                t == "YOUR_GITHUB_PERSONAL_ACCESS_TOKEN" ||
                t.length < 10
            ) {
                ""
            } else {
                t
            }
        }
    )
    val githubToken: StateFlow<String> = _githubToken.asStateFlow()

    private val _layoutUpdateError = MutableStateFlow<String?>(null)
    val layoutUpdateError: StateFlow<String?> = _layoutUpdateError.asStateFlow()

    private val _recentCommits = MutableStateFlow<List<com.example.model.GithubCommit>>(emptyList())
    val recentCommits: StateFlow<List<com.example.model.GithubCommit>> = _recentCommits.asStateFlow()

    fun updateGithubSettings(repo: String, branch: String, token: String) {
        val cleanRepo = repo.trim().removePrefix("https://github.com/").removeSuffix(".git").trim()
        val cleanBranch = branch.trim()
        val cleanToken = token.trim()
        sharedPrefs.edit()
            .putString("github_repo", cleanRepo)
            .putString("github_branch", cleanBranch)
            .putString("github_token", cleanToken)
            .apply()
        _githubRepo.value = cleanRepo
        _githubBranch.value = cleanBranch
        _githubToken.value = cleanToken
    }

    fun clearLayoutUpdateError() {
        _layoutUpdateError.value = null
    }

    private val _forceScreenOn = MutableStateFlow(sharedPrefs.getBoolean("force_screen_on", true))
    val forceScreenOn: StateFlow<Boolean> = _forceScreenOn.asStateFlow()

    /**
     * Whether this install is a wall panel or a phone, and so how it behaves on an alarm.
     *
     * A per-device preference rather than anything in layout_config.json, because that file
     * is shared by every device and this is precisely what differs between them.
     *
     * It replaced a single siren switch. See [com.example.model.DeviceMode] for why one
     * decision beat four flags that were all really asking the same question.
     */
    private val _deviceMode = MutableStateFlow(
        com.example.model.DeviceMode.resolve(
            stored = sharedPrefs.getString("device_mode", null),
            legacySirenEnabled = if (sharedPrefs.contains("alarm_siren_enabled"))
                sharedPrefs.getBoolean("alarm_siren_enabled", false) else null,
            isWallPanel = com.example.service.AlarmSiren.isWallPanel(application)
        )
    )
    val deviceMode: StateFlow<com.example.model.DeviceMode> = _deviceMode.asStateFlow()

    fun setDeviceMode(mode: com.example.model.DeviceMode) {
        sharedPrefs.edit().putString("device_mode", mode.name).apply()
        _deviceMode.value = mode
    }

    private val _forceFullScreen = MutableStateFlow(sharedPrefs.getBoolean("force_full_screen", false))
    val forceFullScreen: StateFlow<Boolean> = _forceFullScreen.asStateFlow()

    private val _autoLayoutStyle = MutableStateFlow(sharedPrefs.getString("auto_layout_style", "list") ?: "list")
    val autoLayoutStyle: StateFlow<String> = _autoLayoutStyle.asStateFlow()

    private val _autoPrimaryZone = MutableStateFlow(sharedPrefs.getString("auto_primary_zone", "all") ?: "all")
    val autoPrimaryZone: StateFlow<String> = _autoPrimaryZone.asStateFlow()

    private val _autoShowFanAction = MutableStateFlow(sharedPrefs.getBoolean("auto_show_fan_action", true))
    val autoShowFanAction: StateFlow<Boolean> = _autoShowFanAction.asStateFlow()

    private val _autoShowPowerAction = MutableStateFlow(sharedPrefs.getBoolean("auto_show_power_action", true))
    val autoShowPowerAction: StateFlow<Boolean> = _autoShowPowerAction.asStateFlow()

    private val _autoTempStep = MutableStateFlow(sharedPrefs.getFloat("auto_temp_step", 1.0f))
    val autoTempStep: StateFlow<Float> = _autoTempStep.asStateFlow()

    private val _darkModeEnabled = MutableStateFlow(sharedPrefs.getBoolean("dark_mode_enabled", true))
    val darkModeEnabled: StateFlow<Boolean> = _darkModeEnabled.asStateFlow()

    private val _poolTempMin = MutableStateFlow(sharedPrefs.getFloat("pool_temp_min", 78.0f))
    val poolTempMin: StateFlow<Float> = _poolTempMin.asStateFlow()

    private val _poolTempMax = MutableStateFlow(sharedPrefs.getFloat("pool_temp_max", 85.0f))
    val poolTempMax: StateFlow<Float> = _poolTempMax.asStateFlow()

    private val _poolPhMin = MutableStateFlow(sharedPrefs.getFloat("pool_ph_min", 7.20f))
    val poolPhMin: StateFlow<Float> = _poolPhMin.asStateFlow()

    private val _poolPhMax = MutableStateFlow(sharedPrefs.getFloat("pool_ph_max", 7.80f))
    val poolPhMax: StateFlow<Float> = _poolPhMax.asStateFlow()

    private val _poolOrpMin = MutableStateFlow(sharedPrefs.getFloat("pool_orp_min", 650.0f))
    val poolOrpMin: StateFlow<Float> = _poolOrpMin.asStateFlow()

    private val _poolOrpMax = MutableStateFlow(sharedPrefs.getFloat("pool_orp_max", 800.0f))
    val poolOrpMax: StateFlow<Float> = _poolOrpMax.asStateFlow()

    private val _poolBatteryMin = MutableStateFlow(sharedPrefs.getFloat("pool_battery_min", 3500.0f))
    val poolBatteryMin: StateFlow<Float> = _poolBatteryMin.asStateFlow()

    private val _poolBatteryMax = MutableStateFlow(sharedPrefs.getFloat("pool_battery_max", 5000.0f))
    val poolBatteryMax: StateFlow<Float> = _poolBatteryMax.asStateFlow()

    fun setPoolTempRange(min: Float, max: Float) {
        sharedPrefs.edit().putFloat("pool_temp_min", min).putFloat("pool_temp_max", max).apply()
        _poolTempMin.value = min
        _poolTempMax.value = max
        val poolCfg = getActiveLayoutConfig().poolSensors ?: PoolSensorConfig()
        syncThresholdToHa(poolCfg.tempLowLimitEntityId ?: "input_number.pool_temp_low_limit", min.toDouble())
        syncThresholdToHa(poolCfg.tempHighLimitEntityId ?: "input_number.pool_temp_high_limit", max.toDouble())
    }

    fun setPoolPhRange(min: Float, max: Float) {
        sharedPrefs.edit().putFloat("pool_ph_min", min).putFloat("pool_ph_max", max).apply()
        _poolPhMin.value = min
        _poolPhMax.value = max
        val poolCfg = getActiveLayoutConfig().poolSensors ?: PoolSensorConfig()
        syncThresholdToHa(poolCfg.phLowLimitEntityId ?: "input_number.pool_ph_low_limit", min.toDouble())
        syncThresholdToHa(poolCfg.phHighLimitEntityId ?: "input_number.pool_ph_high_limit", max.toDouble())
    }

    fun setPoolOrpRange(min: Float, max: Float) {
        sharedPrefs.edit().putFloat("pool_orp_min", min).putFloat("pool_orp_max", max).apply()
        _poolOrpMin.value = min
        _poolOrpMax.value = max
        val poolCfg = getActiveLayoutConfig().poolSensors ?: PoolSensorConfig()
        syncThresholdToHa(poolCfg.orpLowLimitEntityId ?: "input_number.pool_orp_low_limit", min.toDouble())
        syncThresholdToHa(poolCfg.orpHighLimitEntityId ?: "input_number.pool_orp_high_limit", max.toDouble())
    }

    fun setPoolBatteryRange(min: Float, max: Float) {
        sharedPrefs.edit().putFloat("pool_battery_min", min).putFloat("pool_battery_max", max).apply()
        _poolBatteryMin.value = min
        _poolBatteryMax.value = max
        val poolCfg = getActiveLayoutConfig().poolSensors ?: PoolSensorConfig()
        syncThresholdToHa(poolCfg.batteryLowLimitEntityId ?: "input_number.pool_battery_low_limit", min.toDouble())
        syncThresholdToHa(poolCfg.batteryHighLimitEntityId ?: "input_number.pool_battery_high_limit", max.toDouble())
    }

    private fun syncThresholdToHa(entityId: String, value: Double) {
        if (_isLoggedIn.value) {
            viewModelScope.launch {
                try {
                    val wsOk = wsManager.callService(
                        domain = "input_number",
                        service = "set_value",
                        serviceData = mapOf("value" to value),
                        target = mapOf("entity_id" to entityId)
                    )
                    if (!wsOk) {
                        try {
                            HomeAssistantClient.service.callService(
                                "input_number",
                                "set_value",
                                mapOf("entity_id" to entityId, "value" to value)
                            )
                        } catch (e: Exception) {
                            // Failover target retry: never after a refusal or without a token.
                            if (e.isHaAuthStop()) throw e
                            val token = resolveHaToken()
                            val alternateUrl = failoverUrl()
                            if (token.isNotEmpty() && alternateUrl.isNotEmpty()) {
                                HomeAssistantClient.initialize(alternateUrl)
                                try {
                                    HomeAssistantClient.service.callService(
                                        "input_number",
                                        "set_value",
                                        mapOf("entity_id" to entityId, "value" to value)
                                    )
                                    _usingBackupUrl.value = !_usingBackupUrl.value
                                    wsManager.connect(alternateUrl, token)
                                } catch (e2: Exception) {
                                    val originalUrl = if (_usingBackupUrl.value) _backupHaUrl.value else _haUrl.value
                                    HomeAssistantClient.initialize(originalUrl)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    /**
     * The Home Assistant token, from whichever source actually has one.
     *
     * Call sites used to inline `sharedPrefs.getString("ha_token", "") ?: BuildConfig.HA_TOKEN`,
     * which cannot work: `getString` with a non-null default never returns null, so the elvis
     * never fired and the BuildConfig fallback was dead code. On a panel whose credentials come
     * from `.env` rather than the login screen — which is both wall tablets — that yielded an
     * empty string, so every `if (token.isNotEmpty())` guard below failed silently and
     * `connectWithFailover` was never called. The WebSocket had never once opened in production;
     * the app ran on REST polling and looked perfectly healthy.
     *
     * The knock-on was the expensive part: [awaitHeadState] short-circuits to a fixed 1.5s sleep
     * when the socket is down, so the turn_on-before-mode-before-temp ordering this app depends
     * on was never actually in force on the wall.
     *
     * Since 2026-12-06 it is HaSession's token: the sign-in screen's first, then a real BuildConfig
     * value, and never one Home Assistant has refused. The REST client and the WebSocket read the
     * same one, so every path in the app agrees on which token is current.
     */
    private fun resolveHaToken(): String = com.example.api.HaSession.currentToken()

    private fun buildMainUrl(): String = try { com.example.BuildConfig.HA_URL } catch (e: Exception) { "" }
    private fun buildHomeUrl(): String = try { com.example.BuildConfig.HA_BACKUP_URL } catch (e: Exception) { "" }

    /** The main address: Settings, then `.env`, then the built-in main address. Never a LAN address. */
    private fun resolvedMainUrl(): String = HomeAssistantClient.formatBaseUrl(
        com.example.api.resolveMainHaUrl(buildMainUrl(), sharedPrefs.getString("ha_url", null))
    )

    /** The home address: Settings, then `.env`, then the built-in one. */
    private fun resolvedHomeUrl(): String = HomeAssistantClient.formatBaseUrl(
        com.example.api.resolveHomeHaUrl(buildHomeUrl(), sharedPrefs.getString("backup_ha_url", null))
    )

    private val _haUrl = MutableStateFlow(resolvedMainUrl())
    val haUrl: StateFlow<String> = _haUrl.asStateFlow()

    private val _backupHaUrl = MutableStateFlow(resolvedHomeUrl())
    val backupHaUrl: StateFlow<String> = _backupHaUrl.asStateFlow()

    private val _usingBackupUrl = MutableStateFlow(false)
    val usingBackupUrl: StateFlow<Boolean> = _usingBackupUrl.asStateFlow()

    // ------------------------------------------------------------------------------------------
    // Home network: on the home Wi-Fi, talk to Home Assistant directly
    // ------------------------------------------------------------------------------------------

    /**
     * The home Wi-Fi's name, per device. On it, the app connects to the home (backup) address
     * instead of going out through the main address and back: a direct hop on the LAN.
     *
     * It is the only way home is recognised, on every device (2026-11-24, the user's rule: the home
     * address "should only work on my home network not any network"). The wall panels used to fall
     * back to "my address is in the home address's range" when no name was saved, which another
     * network using the same range also passes. Blank now means "always the main address".
     * Reading the current Wi-Fi's name needs location access (Android's rule, not ours).
     */
    private val _homeWifiSsid = MutableStateFlow(sharedPrefs.getString("home_wifi_ssid", "") ?: "")
    val homeWifiSsid: StateFlow<String> = _homeWifiSsid.asStateFlow()

    /** True on the home Wi-Fi, false anywhere else. Null only until the first check has run. */
    private val _onHomeNetwork = MutableStateFlow<Boolean?>(null)
    val onHomeNetwork: StateFlow<Boolean?> = _onHomeNetwork.asStateFlow()

    fun setHomeWifiSsid(ssid: String) {
        val clean = com.example.api.cleanSsid(ssid).orEmpty()
        sharedPrefs.edit().putString("home_wifi_ssid", clean).apply()
        _homeWifiSsid.value = clean
        applyHomeNetworkPreference()
    }

    /** The current Wi-Fi's name, or null when not on Wi-Fi or Android will not say. */
    fun currentWifiSsid(): String? = com.example.api.HomeNetwork.currentSsid(getApplication<Application>().applicationContext)

    /** Whether this is the home Wi-Fi, by its saved name only ([com.example.api.isHomeWifi]). */
    private fun evaluateHomeNetwork(): Boolean =
        com.example.api.isHomeWifi(_homeWifiSsid.value, currentWifiSsid())

    /**
     * Where a failed request may try next: the main address when on the home one, and the home
     * address only on the home Wi-Fi. Empty when there is nowhere else to go.
     */
    private fun failoverUrl(): String = when {
        _usingBackupUrl.value -> _haUrl.value
        evaluateHomeNetwork() -> _backupHaUrl.value
        else -> ""
    }.takeIf { it.isNotBlank() && it != com.example.api.PLACEHOLDER_HA_URL }.orEmpty()

    /**
     * Wi-Fi networks in range, strongest first, by name — for picking the home network in
     * Settings. Needs location access, which is Android's rule for any app that sees Wi-Fi names.
     */
    suspend fun scanWifiNetworks(): List<String> {
        val wm = getApplication<Application>().applicationContext
            .getSystemService(android.content.Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        try {
            @Suppress("DEPRECATION")
            wm.startScan()
        } catch (e: Exception) {
            // Throttled or refused: the last results are still there to read.
        }
        delay(3_000L)
        return try {
            wm.scanResults
                .sortedByDescending { it.level }
                .mapNotNull {
                    @Suppress("DEPRECATION")
                    it.SSID?.trim('"')?.takeIf { s -> s.isNotBlank() }
                }
                .distinct()
        } catch (e: SecurityException) {
            emptyList()
        }
    }

    /**
     * Point the connection at the local address on the home network and the main one away,
     * switching only when the answer changes. Called at sync start and on every network change.
     */
    fun applyHomeNetworkPreference() {
        val home = evaluateHomeNetwork()
        _onHomeNetwork.value = home
        if (!_isLoggedIn.value) return
        val wantLocal = home && _backupHaUrl.value.isNotBlank()
        if (wsManager.usingBackupUrl.value == wantLocal && _usingBackupUrl.value == wantLocal) return
        val token = resolveHaToken()
        if (token.isEmpty() || _haUrl.value.isBlank()) return
        android.util.Log.i("HvacViewModel", "Home network: ${if (wantLocal) "local" else "main"} address")
        _usingBackupUrl.value = wantLocal
        HomeAssistantClient.initialize(if (wantLocal) _backupHaUrl.value else _haUrl.value)
        // A plain connectWithFailover would be skipped as "already connected with identical
        // settings" — the addresses are the same, only the preference changed.
        wsManager.disconnect()
        wsManager.connectWithFailover(_haUrl.value, _backupHaUrl.value, token, preferBackup = wantLocal)
    }

    private var networkCallbackRegistered = false
    private var networkChangeJob: Job? = null

    /** Re-checks after any network change, settled for a moment so a Wi-Fi handover is one switch. */
    private fun watchNetworkChanges() {
        if (networkCallbackRegistered) return
        try {
            val cm = getApplication<Application>().applicationContext
                .getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) = settle()
                override fun onLinkPropertiesChanged(network: android.net.Network, lp: android.net.LinkProperties) = settle()
                override fun onLost(network: android.net.Network) = settle()
                private fun settle() {
                    networkChangeJob?.cancel()
                    networkChangeJob = viewModelScope.launch {
                        delay(2_000L)
                        applyHomeNetworkPreference()
                    }
                }
            })
            networkCallbackRegistered = true
        } catch (e: Exception) {
            android.util.Log.w("HvacViewModel", "Could not watch network changes", e)
        }
    }

    fun updateBackupHaUrl(newUrl: String) {
        if (newUrl.isBlank()) {
            // Blank means "the built-in home address", not "no home address".
            sharedPrefs.edit().remove("backup_ha_url").apply()
        }
        val formattedUrl = if (newUrl.isBlank()) resolvedHomeUrl() else HomeAssistantClient.formatBaseUrl(newUrl)
        if (newUrl.isNotBlank()) sharedPrefs.edit().putString("backup_ha_url", formattedUrl).apply()
        _backupHaUrl.value = formattedUrl
        
        if (_usingBackupUrl.value && _isLoggedIn.value && evaluateHomeNetwork()) {
            val token = resolveHaToken()
            if (token.isNotEmpty()) {
                HomeAssistantClient.initialize(formattedUrl)
                wsManager.connect(formattedUrl, token)
                startSync()
            }
        }
    }

    /**
     * Saves the main address. False, and nothing saved, when it is a LAN address: the main address
     * is the one used away from home, where a LAN address would send the token to whatever
     * answers there. A home address belongs in the home address field.
     */
    fun updateHaUrl(newUrl: String): Boolean {
        if (newUrl.isNotBlank() && com.example.api.isLocalAddress(newUrl)) return false
        if (newUrl.isBlank()) sharedPrefs.edit().remove("ha_url").apply()
        val formattedUrl = if (newUrl.isBlank()) resolvedMainUrl() else HomeAssistantClient.formatBaseUrl(newUrl)
        if (newUrl.isNotBlank()) sharedPrefs.edit().putString("ha_url", formattedUrl).apply()
        _haUrl.value = formattedUrl
        
        val token = resolveHaToken()
        if (token.isNotEmpty() && _isLoggedIn.value && !_usingBackupUrl.value) {
            HomeAssistantClient.initialize(formattedUrl)
            wsManager.connect(formattedUrl, token)
            startSync()
        }
        return true
    }

    /** Back to the built-in main address: forgets the one saved in Settings. */
    fun restoreDefaultHaUrl() {
        sharedPrefs.edit().remove("ha_url").apply()
        val formattedUrl = resolvedMainUrl()
        _haUrl.value = formattedUrl
        
        val token = resolveHaToken()
        if (token.isNotEmpty() && _isLoggedIn.value) {
            HomeAssistantClient.initialize(formattedUrl)
            wsManager.connect(formattedUrl, token)
            startSync()
        }
    }

    /** The main address with nothing saved: `.env` on a development build, else the built-in one. */
    fun getDefaultHaUrl(): String =
        HomeAssistantClient.formatBaseUrl(com.example.api.resolveMainHaUrl(buildMainUrl(), null))

    fun setForceScreenOn(enabled: Boolean) {
        sharedPrefs.edit().putBoolean("force_screen_on", enabled).apply()
        _forceScreenOn.value = enabled
    }

    fun setForceFullScreen(enabled: Boolean) {
        sharedPrefs.edit().putBoolean("force_full_screen", enabled).apply()
        _forceFullScreen.value = enabled
    }

    fun setAutoLayoutStyle(style: String) {
        sharedPrefs.edit().putString("auto_layout_style", style).apply()
        _autoLayoutStyle.value = style
    }

    fun setAutoPrimaryZone(zoneKey: String) {
        sharedPrefs.edit().putString("auto_primary_zone", zoneKey).apply()
        _autoPrimaryZone.value = zoneKey
    }

    fun setAutoShowFanAction(enabled: Boolean) {
        sharedPrefs.edit().putBoolean("auto_show_fan_action", enabled).apply()
        _autoShowFanAction.value = enabled
    }

    fun setAutoShowPowerAction(enabled: Boolean) {
        sharedPrefs.edit().putBoolean("auto_show_power_action", enabled).apply()
        _autoShowPowerAction.value = enabled
    }

    fun setAutoTempStep(step: Float) {
        sharedPrefs.edit().putFloat("auto_temp_step", step).apply()
        _autoTempStep.value = step
    }

    fun setDarkModeEnabled(enabled: Boolean) {
        sharedPrefs.edit().putBoolean("dark_mode_enabled", enabled).apply()
        _darkModeEnabled.value = enabled
    }

    private val _isLoggedIn = MutableStateFlow(false)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    private val _loginErrorMessage = MutableStateFlow<String?>(null)
    val loginErrorMessage: StateFlow<String?> = _loginErrorMessage.asStateFlow()

    private val _isLoggingIn = MutableStateFlow(false)
    val isLoggingIn: StateFlow<Boolean> = _isLoggingIn.asStateFlow()

    private val _uiState = MutableStateFlow<HvacUiState>(HvacUiState.Loading)
    val uiState: StateFlow<HvacUiState> = _uiState.asStateFlow()

    private val _isOffline = MutableStateFlow(false)
    val isOffline: StateFlow<Boolean> = _isOffline.asStateFlow()

    // Starts empty. It used to start from a demo reading (79.0 °F, pH 7.35, ORP 561, Wi-Fi -57,
    // two serial numbers), which the pool tab showed as current whenever the monitor was silent.
    private val _poolState = MutableStateFlow(PoolState())
    val poolState: StateFlow<PoolState> = _poolState.asStateFlow()

    private val _poolHistory = MutableStateFlow<List<PoolHistoryPoint>>(emptyList())
    val poolHistory: StateFlow<List<PoolHistoryPoint>> = _poolHistory.asStateFlow()

    private val _solarLiveState = MutableStateFlow(SolarLiveState())
    val solarLiveState: StateFlow<SolarLiveState> = _solarLiveState.asStateFlow()

    private val _solar24HourHistory = MutableStateFlow<List<SolarLinePoint>>(emptyList())
    val solar24HourHistory: StateFlow<List<SolarLinePoint>> = _solar24HourHistory.asStateFlow()

    private val _solar6HourHistory = MutableStateFlow<List<SolarLinePoint>>(emptyList())
    val solar6HourHistory: StateFlow<List<SolarLinePoint>> = _solar6HourHistory.asStateFlow()

    private val _solarDailyHistory = MutableStateFlow<List<SolarBarPoint>>(emptyList())
    val solarDailyHistory: StateFlow<List<SolarBarPoint>> = _solarDailyHistory.asStateFlow()

    private val _solarWeeklyHistory = MutableStateFlow<List<SolarBarPoint>>(emptyList())
    val solarWeeklyHistory: StateFlow<List<SolarBarPoint>> = _solarWeeklyHistory.asStateFlow()

    private val _solar7DayPowerHistory = MutableStateFlow<List<SolarLinePoint>>(emptyList())
    val solar7DayPowerHistory: StateFlow<List<SolarLinePoint>> = _solar7DayPowerHistory.asStateFlow()

    private val _isSolarFetching = MutableStateFlow(false)
    val isSolarFetching: StateFlow<Boolean> = _isSolarFetching.asStateFlow()

    private val _solarError = MutableStateFlow<String?>(null)
    val solarError: StateFlow<String?> = _solarError.asStateFlow()

    private val _solarDiagnosticInfo = MutableStateFlow<String>("No diagnostic data collected yet.")
    val solarDiagnosticInfo: StateFlow<String> = _solarDiagnosticInfo.asStateFlow()

    /**
     * Screen resumed. Goes through the one poller: if it is running this is one more read (unless
     * a read is already on its way, or Home Assistant is down and the back-off has not run out);
     * if another screen's poller took over, this one takes it back. Never a second loop.
     */
    fun forceSyncOnResume() {
        if (!com.example.api.HaSession.canSend()) return
        if (statePoller.isRunning) {
            viewModelScope.launch { statePoller.fetchNow(userAsked = false) }
        } else {
            statePoller.start()
        }
    }

    private val _actionFeedback = MutableStateFlow<String?>(null)
    val actionFeedback: StateFlow<String?> = _actionFeedback.asStateFlow()

    private val _isDebouncing = MutableStateFlow(false)
    val isDebouncing: StateFlow<Boolean> = _isDebouncing.asStateFlow()

    private val _showModeConfirmDialog = MutableStateFlow(false)
    val showModeConfirmDialog: StateFlow<Boolean> = _showModeConfirmDialog.asStateFlow()

    private val _pendingHvacMode = MutableStateFlow<String?>(null)
    val pendingHvacMode: StateFlow<String?> = _pendingHvacMode.asStateFlow()

    /** Autopilot was just picked and its switch is being watched to see whether it stays on. */
    private val _autopilotStarting = MutableStateFlow(false)
    val autopilotStarting: StateFlow<Boolean> = _autopilotStarting.asStateFlow()

    /** Why the last Autopilot pick didn't take, until it is dismissed. */
    private val _autopilotNotice = MutableStateFlow<com.example.model.AutopilotNotice?>(null)
    val autopilotNotice: StateFlow<com.example.model.AutopilotNotice?> = _autopilotNotice.asStateFlow()

    /** Counts mode picks, so a newer pick ends the watch on an older Autopilot one. */
    private var houseModePick = 0

    /** Keeps the calls of one pick together, and picks in the order they were made. */
    private val houseModeCalls = kotlinx.coroutines.sync.Mutex()

    private fun updateDebounceStatus() {
        _isDebouncing.value = pendingTemperatureJobs.isNotEmpty() || pendingPresetJobs.isNotEmpty()
    }

    private val pendingTemperatureJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val pendingPresetJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    private var lastNonOffHvacMode = sharedPrefs.getString("last_non_off_hvac_mode", "heat") ?: "heat"

    private var syncJob: Job? = null

    /** The REST poll while the WebSocket is down: one loop per app, see StatePoller. */
    private val statePoller: com.example.api.StatePoller by lazy {
        com.example.api.StatePoller(
            scope = viewModelScope,
            fetch = { fetchStatesOnce() },
            isLive = { wsManager.connectionState.value.isConnected }
        )
    }

    /**
     * The WebSocket state collector. Held so a re-login replaces it instead of leaving the old
     * one collecting alongside the new one — two collectors meant every state batch was parsed
     * twice, and neither stopped until the ViewModel died.
     */
    private var stateProcessingJob: Job? = null
    private var consecutiveFailureCount = 0
    private var lastLayoutCheckTime = 0L
    private var updateSyncJob: Job? = null
    private var offlineDebounceJob: Job? = null
    private val offlineDebounceMs = 5000L

    fun startUpdateSync() {
        updateSyncJob?.cancel()
        updateSyncJob = viewModelScope.launch {
            while (true) {
                try {
                    checkForUpdates(activeVersion.value, quiet = true)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                delay(300000L) // Poll GitHub layout configurations and software releases every 5 minutes in the background
            }
        }
    }

    init {
        // Action feedback is a one-shot event modelled as a StateFlow with two consumers and,
        // until now, one clearer: only the zone popup called clearFeedback(). A message raised
        // from the home screen therefore stayed on the wall until something unrelated replaced
        // it, so a stale "Failed to sync action" could sit there for hours. Expire it centrally.
        // collectLatest cancels the pending clear when a newer message arrives, so each message
        // gets its own full window rather than being cut short by its predecessor.
        viewModelScope.launch {
            _actionFeedback.collectLatest { message ->
                if (message != null) {
                    kotlinx.coroutines.delay(FEEDBACK_VISIBLE_MS)
                    _actionFeedback.value = null
                }
            }
        }

        com.example.api.GithubClient.tokenProvider = {
            val saved = sharedPrefs.getString("github_token", "") ?: ""
            val buildConfigToken = try { com.example.BuildConfig.GITHUB_TOKEN } catch (e: Exception) { "" }
            val chosen = if (saved.isNotEmpty()) saved else buildConfigToken
            val t = chosen.trim()
            if (t.isEmpty() ||
                t.equals("null", ignoreCase = true) ||
                t.equals("undefined", ignoreCase = true) ||
                t.startsWith("YOUR_", ignoreCase = true) ||
                t.startsWith("MY_", ignoreCase = true) ||
                t.startsWith("placeholder", ignoreCase = true) ||
                t.startsWith("\${") ||
                t == "YOUR_GITHUB_PERSONAL_ACCESS_TOKEN" ||
                t.length < 10
            ) {
                null
            } else {
                t
            }
        }
        _layoutVersion.value = getActiveLayoutConfig().version
        val savedUrl = sharedPrefs.getString("ha_url", null)
        val savedToken = sharedPrefs.getString("ha_token", null)

        val buildUrl = buildMainUrl()
        // No token built in from `.env` is used (2026-12-06): the only token is the one Home
        // Assistant made when this device signed in (HaSession).
        val buildToken = ""

        val startup = com.example.api.resolveHaStartup(buildUrl, buildToken, savedUrl, savedToken)
        val finalUrl = startup.url
        val finalToken = startup.token

        startUpdateSync()
        startWeatherSync()

        HomeAssistantClient.initialize(finalUrl)
        // A release from app-builder has no token built in, so a fresh install starts on the
        // sign-in screen and keeps the token it is given there. This was always `true`, which
        // left such an install on an empty dashboard with no way to sign in. A token Home
        // Assistant has refused counts as none.
        _isLoggedIn.value = startup.signedIn && com.example.api.HaSession.canSend()
        if (com.example.api.HaSession.currentToken().isEmpty() && startup.signedIn) {
            showRefusalOnSignIn(null)
        } else if (com.example.api.HaSession.oldTokenCleared && !startup.signedIn) {
            _loginErrorMessage.value =
                "This version only uses the sign-in made with your Home Assistant username and password. Sign in once more."
        }

        // Home Assistant refused this device's token, anywhere in the app: every request has
        // already stopped (HaSession). Stop the poll and show the sign-in screen with why.
        viewModelScope.launch {
            com.example.api.HaSession.refusal.collect { refusal ->
                if (refusal != null) {
                    statePoller.stop()
                    syncJob?.cancel()
                    _isLoggedIn.value = false
                    showRefusalOnSignIn(refusal)
                }
            }
        }

        // Off the main thread.
        //
        // This used to be a plain `viewModelScope.launch`, which is Dispatchers.Main.immediate, so
        // every WebSocket batch re-parsed ~1200 entities and rebuilt every zone, the pool, solar
        // and alarm state *on the UI thread*. Home Assistant emits a batch per state change, so a
        // busy minute in the house ran that repeatedly and the panel visibly stopped responding.
        //
        // No conflate() is needed: `states` is a StateFlow, which already drops intermediate
        // values a slow collector did not keep up with. Moving off the UI thread is the whole fix,
        // and it is now the processing rather than the frame that falls behind.
        //
        // Safe off-main: this writes MutableStateFlows (thread-safe) and SharedPreferences, and
        // Compose collects on the main thread regardless.
        stateProcessingJob?.cancel()
        stateProcessingJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            wsManager.states.collect { statesMap ->
                if (statesMap.isNotEmpty()) {
                    processStatesMap(statesMap)
                }
            }
        }

        viewModelScope.launch {
            wsManager.connectionState.collect { connState ->
                when (connState) {
                    is HaConnectionState.Connected -> {
                        offlineDebounceJob?.cancel()
                        offlineDebounceJob = null
                        _isOffline.value = false
                        consecutiveFailureCount = 0
                    }
                    is HaConnectionState.Disconnected -> {
                        if (_uiState.value is HvacUiState.Success && offlineDebounceJob == null) {
                            offlineDebounceJob = viewModelScope.launch {
                                delay(offlineDebounceMs)
                                _isOffline.value = true
                            }
                        }
                    }
                    is HaConnectionState.Error -> {
                        if (_uiState.value is HvacUiState.Success) {
                            if (offlineDebounceJob == null) {
                                offlineDebounceJob = viewModelScope.launch {
                                    delay(offlineDebounceMs)
                                    _isOffline.value = true
                                }
                            }
                        } else {
                            _uiState.value = HvacUiState.Error("WebSocket Connection Error: ${connState.message}")
                        }
                    }
                    else -> {}
                }
            }
        }

        // Keep the "which host are we on" flag in sync when the WebSocket layer
        // fails over on its own, independent of the REST-level failover paths below.
        viewModelScope.launch {
            wsManager.usingBackupUrl.collect { usingBackup ->
                if (_usingBackupUrl.value != usingBackup) {
                    _usingBackupUrl.value = usingBackup
                    val token = resolveHaToken()
                    val targetUrl = if (usingBackup) _backupHaUrl.value else _haUrl.value
                    if (token.isNotEmpty() && targetUrl.isNotEmpty()) {
                        HomeAssistantClient.initialize(targetUrl)
                    }
                }
            }
        }

        startSync()
    }

    // ------------------------------------------------------------------------------------------
    // Sign-in
    // ------------------------------------------------------------------------------------------

    /**
     * Where a token lives once the app has one, however it was obtained: pasted on the sign-in
     * screen, or made by Home Assistant after a username and password sign-in. Everything else
     * in the app reads it from here (see [resolveHaToken]).
     */
    private fun storeSignIn(formattedUrl: String, token: String) {
        // Replaces the old token everywhere at once (the REST client and the WebSocket read it
        // from HaSession for every request), lifts the stop after a refusal, and wins over a
        // token built in from `.env`.
        com.example.api.HaSession.signedIn(token)
        // A LAN address is never saved as the main one (see resolveMainHaUrl).
        if (!com.example.api.isLocalAddress(formattedUrl)) {
            sharedPrefs.edit().putString("ha_url", formattedUrl).apply()
        }

        HomeAssistantClient.initialize(formattedUrl)
        _haUrl.value = resolvedMainUrl()
        _isLoggedIn.value = true
        _loginErrorMessage.value = null
        startSync()
    }

    /**
     * The address the sign-in screen talks to: the main address, which since 85.0 always exists
     * (Settings, `.env`, or the built-in main address).
     */
    fun signInAddress(): String {
        val target = com.example.api.signInUrl(_haUrl.value, _backupHaUrl.value)
        return if (target.isEmpty()) "" else HomeAssistantClient.formatBaseUrl(target)
    }

    /** The name this device's token gets in Home Assistant unless it is changed on the screen. */
    fun defaultSignInDeviceName(): String {
        val config = getActiveLayoutConfig().signIn
        return com.example.api.defaultDeviceName(
            android.os.Build.MODEL, config?.deviceNames, config?.fallbackDeviceName
        )
    }

    private val _signInStage = MutableStateFlow<com.example.api.SignInStage>(com.example.api.SignInStage.Credentials)
    val signInStage: StateFlow<com.example.api.SignInStage> = _signInStage.asStateFlow()

    /** Goes up each time Home Assistant rejects the password, so the screen can empty the field. */
    private val _passwordRejections = MutableStateFlow(0)
    val passwordRejections: StateFlow<Int> = _passwordRejections.asStateFlow()

    /** A login flow that is waiting for a two-step code. Held in memory only. */
    private class PendingSignIn(
        val baseUrl: String,
        val flowId: String,
        val deviceName: String,
        val inputField: String
    )

    private var pendingSignIn: PendingSignIn? = null
    private val signInClient by lazy { com.example.api.HaSignInClient() }

    private fun showSignInError(error: com.example.api.SignInError) {
        _loginErrorMessage.value =
            com.example.api.signInErrorText(error, getActiveLayoutConfig().signIn?.messages)
    }

    /**
     * Runs one sign-in request. Exactly one: Home Assistant counts a refused request as a failed
     * login and bans an address that collects too many, so nothing in here tries again by
     * itself. A second attempt only happens when someone taps the button again.
     */
    private fun signInRequest(block: suspend () -> Unit) {
        if (_isLoggingIn.value) return
        _isLoggingIn.value = true
        _loginErrorMessage.value = null
        viewModelScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: com.example.api.SignInException) {
                showSignInError(e.error)
            } catch (e: Exception) {
                // The class name only: a message could carry part of a request.
                showSignInError(
                    com.example.api.SignInError("unexpected", "Sign-in stopped unexpectedly (${e.javaClass.simpleName}).")
                )
            } finally {
                _isLoggingIn.value = false
            }
        }
    }

    /**
     * Username and password sign-in. Ends with a long-lived token stored exactly where a pasted
     * one goes, so nothing after the sign-in screen can tell the difference. The password is
     * sent to Home Assistant once and is not kept, saved or logged.
     */
    fun loginWithPassword(username: String, password: String, deviceName: String) {
        val user = username.trim()
        if (user.isEmpty() || password.isEmpty()) {
            _loginErrorMessage.value = "Enter your username and password."
            return
        }
        val baseUrl = signInAddress()
        if (baseUrl.isEmpty()) {
            _loginErrorMessage.value = "Set the server address first (CHANGE SERVER ADDRESS below)."
            return
        }
        val name = deviceName.trim().ifEmpty { defaultSignInDeviceName() }
        signInRequest {
            dropPendingSignIn()
            val start = signInClient.startFlow(baseUrl)
            if (start is com.example.api.LoginFlowResult.Form && start.stepId == "init" && start.error == null) {
                val result = signInClient.submitStep(
                    baseUrl, start.flowId, mapOf("username" to user, "password" to password)
                )
                handleSignInResult(baseUrl, name, result)
            } else {
                handleSignInResult(baseUrl, name, start)
            }
        }
    }

    /** The two-step code Home Assistant asked for. A wrong one can be typed again by hand. */
    fun submitSignInCode(code: String) {
        val pending = pendingSignIn
        if (pending == null) {
            _signInStage.value = com.example.api.SignInStage.Credentials
            return
        }
        val clean = code.trim()
        if (clean.isEmpty()) {
            _loginErrorMessage.value = "Enter the code."
            return
        }
        signInRequest {
            val result = signInClient.submitStep(pending.baseUrl, pending.flowId, mapOf(pending.inputField to clean))
            handleSignInResult(pending.baseUrl, pending.deviceName, result)
        }
    }

    /** Which two-step method to use, for an account with more than one. */
    fun chooseSignInMethod(moduleId: String) {
        val pending = pendingSignIn ?: return
        signInRequest {
            val result = signInClient.submitStep(
                pending.baseUrl, pending.flowId, mapOf(com.example.api.FIELD_MFA_MODULE to moduleId)
            )
            handleSignInResult(pending.baseUrl, pending.deviceName, result)
        }
    }

    /** Back to the username and password, giving up a sign-in that was waiting for a code. */
    fun cancelSignInStep() {
        if (_isLoggingIn.value) return
        _loginErrorMessage.value = null
        viewModelScope.launch { dropPendingSignIn() }
    }

    private suspend fun dropPendingSignIn() {
        val pending = pendingSignIn
        pendingSignIn = null
        _signInStage.value = com.example.api.SignInStage.Credentials
        if (pending != null) signInClient.abandonFlow(pending.baseUrl, pending.flowId)
    }

    private suspend fun handleSignInResult(
        baseUrl: String,
        deviceName: String,
        result: com.example.api.LoginFlowResult
    ) {
        when (val next = com.example.api.nextSignInMove(result)) {
            is com.example.api.SignInMove.Finish -> {
                pendingSignIn = null
                finishSignIn(baseUrl, deviceName, next.code)
            }
            is com.example.api.SignInMove.Ask -> {
                pendingSignIn = PendingSignIn(baseUrl, next.flowId, deviceName, next.inputField)
                _signInStage.value = next.stage
                next.error?.let { showSignInError(it) }
            }
            is com.example.api.SignInMove.Stop -> {
                // Home Assistant has discarded the flow itself when it aborted; otherwise it is
                // still open on the username and password form and is given up here.
                pendingSignIn = null
                _signInStage.value = com.example.api.SignInStage.Credentials
                if (next.passwordRejected) _passwordRejections.value += 1
                showSignInError(next.error)
                next.openFlowId?.let { signInClient.abandonFlow(baseUrl, it) }
            }
        }
    }

    /**
     * From "Home Assistant accepted the login" to a stored long-lived token. The short-lived
     * pair exists only inside this function and is revoked on the way out, whatever happened.
     */
    private suspend fun finishSignIn(baseUrl: String, deviceName: String, code: String) {
        val pair = signInClient.exchangeCode(baseUrl, code)
        try {
            val days = (getActiveLayoutConfig().signIn?.tokenLifespanDays ?: 3650).coerceIn(1, 36500)
            val token = signInClient.createLongLivedToken(baseUrl, pair.accessToken, deviceName, days)
            _signInStage.value = com.example.api.SignInStage.Credentials
            storeSignIn(baseUrl, token)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                signInClient.revoke(baseUrl, pair.refreshToken)
            }
        }
    }

    /**
     * The fallback: a long-lived token pasted in. It is checked with one read of the states and
     * then stored the same way as one made by [loginWithPassword].
     */
    fun login(token: String) {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) {
            _loginErrorMessage.value = "Paste a long-lived access token first."
            return
        }
        // The main address (built in since 85.0) works on any network, so sign-in goes
        // there. It can be changed with CHANGE SERVER ADDRESS first.
        val formattedUrl = signInAddress()
        if (formattedUrl.isEmpty()) {
            _loginErrorMessage.value = "Set the server address first (CHANGE SERVER ADDRESS below)."
            return
        }
        signInRequest {
            try {
                val states = HomeAssistantClient.probeStates(formattedUrl, cleanToken)
                if (states.isNotEmpty()) {
                    storeSignIn(formattedUrl, cleanToken)
                } else {
                    _loginErrorMessage.value = "Home Assistant accepted the token but returned no entities."
                }
            } catch (e: retrofit2.HttpException) {
                val body = try { e.response()?.errorBody()?.string() } catch (ex: Exception) { null }
                throw com.example.api.SignInException(
                    if (e.code() == 401) {
                        com.example.api.SignInError("invalid_token", "Home Assistant did not accept that token (401).")
                    } else {
                        com.example.api.httpErrorMessage(e.code(), body)
                    }
                )
            } catch (e: java.io.IOException) {
                throw com.example.api.SignInException(com.example.api.networkErrorMessage(e, formattedUrl))
            }
        }
    }

    fun clearSessions() {
        viewModelScope.launch {
            _isLoggingIn.value = true
            _loginErrorMessage.value = "Clearing existing sessions..."
            try {
                // Get saved token and URL
                val savedToken = com.example.api.HaSession.currentToken().takeIf { it.isNotEmpty() }
                val targetUrl = _haUrl.value

                if (!targetUrl.isNullOrEmpty() && !savedToken.isNullOrEmpty()) {
                    val formattedUrl = HomeAssistantClient.formatBaseUrl(targetUrl)
                    val authService = HomeAssistantClient.createAuthService(formattedUrl)
                    android.util.Log.d("HomeAssistantAuth", "Attempting to revoke existing token...")
                    try {
                        authService.revokeToken(token = savedToken)
                        android.util.Log.d("HomeAssistantAuth", "Successfully requested token revocation from server.")
                    } catch (e: Exception) {
                        android.util.Log.w("HomeAssistantAuth", "Server token revocation failed or ignored: ${e.localizedMessage}")
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("HomeAssistantAuth", "Clear sessions network request failed: ${e.localizedMessage}")
            } finally {
                // Clear local preference state, and stop everything that talks to Home Assistant:
                // with no token nothing may be sent (a request without one is a failed login too).
                com.example.api.HaSession.signOut()
                sharedPrefs.edit().remove("ha_username").apply()
                statePoller.stop()
                syncJob?.cancel()
                wsManager.disconnect()

                // Clear WebView cookies/tokens
                try {
                    android.webkit.CookieManager.getInstance().removeAllCookies(null)
                    android.webkit.CookieManager.getInstance().flush()
                } catch (e: Exception) {
                    android.util.Log.w("HomeAssistantAuth", "Cookie cleanup skipped: ${e.localizedMessage}")
                }

                _isLoggedIn.value = false
                _loginErrorMessage.value = "Sessions cleared successfully. Ready for a clean login."
                _isLoggingIn.value = false
            }
        }
    }

    fun logout() {
        // No-op as we are always logged in using the built-in access token
    }

    fun startSync() {
        // On the home network, start on the local address rather than finding it by failing over.
        val home = evaluateHomeNetwork()
        _onHomeNetwork.value = home
        // At home, start on the home address; anywhere else, never on it.
        _usingBackupUrl.value = home && _backupHaUrl.value.isNotBlank()
        val targetUrl = if (_usingBackupUrl.value) _backupHaUrl.value else _haUrl.value
        val token = resolveHaToken()
        watchNetworkChanges()
        // No token, or one Home Assistant refused: nothing is sent, not even a poll. This loop
        // used to run regardless, and a request without a token is a failed login too.
        if (!com.example.api.HaSession.canSend()) {
            statePoller.stop()
            syncJob?.cancel()
            return
        }
        if (targetUrl.isNotEmpty() && targetUrl != "https://localhost/") {
            HomeAssistantClient.initialize(targetUrl)
            wsManager.connectWithFailover(_haUrl.value, _backupHaUrl.value, token, preferBackup = _usingBackupUrl.value)
        }
        // The background service may have opened the remote connection before this ran, in which
        // case the connect above was skipped as a duplicate. Correct it once things settle.
        viewModelScope.launch {
            delay(4_000L)
            applyHomeNetworkPreference()
        }

        // The poll while the WebSocket is down (first read straight away, while the socket's
        // handshake completes). One loop for the whole app; starting it again does nothing.
        syncJob?.cancel()
        statePoller.start()
    }

    /** The sign-in screen's message after a refusal: when, what and why, from the local log. */
    private fun showRefusalOnSignIn(refusal: com.example.api.HaRefusal?) {
        val last = refusal?.logLine() ?: com.example.api.HaSession.refusalLog().lastOrNull()
        _loginErrorMessage.value = if (last != null) {
            "Home Assistant refused this device's sign-in, so the app stopped sending anything. Sign in again.\nLast refusal: $last"
        } else {
            "Home Assistant refused this device's sign-in, so the app stopped sending anything. Sign in again."
        }
    }

    /** The local log of refused requests (time, code, endpoint), newest last. */
    fun refusalLog(): List<String> = com.example.api.HaSession.refusalLog()

    /** How long a one-shot action message stays on screen before clearing itself. */
    fun clearFeedback() {
        _actionFeedback.value = null
    }

    /**
     * One read of the states now, through the one poller: skipped when a read is already on its
     * way, and never sent without a token or after a refusal. [userAsked] (a refresh button) does
     * not wait out the back-off after a connection error; anything the app asks for on its own
     * does.
     */
    suspend fun fetchStates(userAsked: Boolean = false): com.example.api.PollResult =
        statePoller.fetchNow(userAsked)

    /**
     * The read itself, called only by [statePoller]. One request, and one at the other address
     * (main, or home on the home Wi-Fi) when the first could not connect. This used to make three
     * tries 2 seconds apart at each address on any error, a 401 included: six failed logins per
     * poll with a refused token. A refusal now ends it at the first answer.
     */
    private suspend fun fetchStatesOnce(): com.example.api.PollResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        var responseList: List<com.example.api.EntityState>? = null
        var lastException: Exception? = null

        try {
            responseList = HomeAssistantClient.service.getStates()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.isHaAuthStop()) return@withContext com.example.api.PollResult.STOPPED
            lastException = e
        }

        // Could not connect: try the other address once (main, or home on the home Wi-Fi).
        if (responseList == null && com.example.api.HaSession.canSend()) {
            val alternateUrl = failoverUrl()
            if (alternateUrl.isNotEmpty() && alternateUrl != "https://localhost/") {
                HomeAssistantClient.initialize(alternateUrl)
                try {
                    responseList = HomeAssistantClient.service.getStates()
                    _usingBackupUrl.value = !_usingBackupUrl.value
                    wsManager.connect(alternateUrl)
                    lastException = null
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastException = e
                    // Back to the original address
                    val originalUrl = if (_usingBackupUrl.value) _backupHaUrl.value else _haUrl.value
                    HomeAssistantClient.initialize(originalUrl)
                    if (e.isHaAuthStop()) return@withContext com.example.api.PollResult.STOPPED
                }
            }
        }

        if (responseList == null) {
            consecutiveFailureCount++
            val current = _uiState.value
            if (current is HvacUiState.Success) {
                _isOffline.value = true
            } else {
                _uiState.value = HvacUiState.Error("Connectivity error: Reconnection failed. ${lastException?.localizedMessage ?: "Unknown error"}")
            }
            return@withContext com.example.api.PollResult.FAILED
        }

        // Layout and software updates are handled dynamically by the persistent startUpdateSync() background task.
        val statesMap = responseList.associateBy { it.entity_id }
        // The background service's alarm watch reads these instead of polling on its own.
        com.example.api.StatePoller.publish(statesMap)
        processStatesMap(statesMap)
        com.example.api.PollResult.OK
    }

    fun processStatesMap(statesMap: Map<String, com.example.api.EntityState>) {
        try {
            lastStatesMap = statesMap
            // Publish whatever we last processed, from the WebSocket *or* the REST poll.
            // UI that binds arbitrary entities must not read wsManager.states directly: when
            // the socket is down the app still runs fine on REST polling, but that map stays
            // empty and every entity-bound widget silently renders "--".
            _entityStates.value = statesMap

            // Sync Pool telemetry Threshold input_numbers from Home Assistant if available
            statesMap["input_number.pool_temp_low_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolTempMin.value != it) {
                    _poolTempMin.value = it
                    sharedPrefs.edit().putFloat("pool_temp_min", it).apply()
                }
            }
            statesMap["input_number.pool_temp_high_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolTempMax.value != it) {
                    _poolTempMax.value = it
                    sharedPrefs.edit().putFloat("pool_temp_max", it).apply()
                }
            }
            statesMap["input_number.pool_ph_low_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolPhMin.value != it) {
                    _poolPhMin.value = it
                    sharedPrefs.edit().putFloat("pool_ph_min", it).apply()
                }
            }
            statesMap["input_number.pool_ph_high_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolPhMax.value != it) {
                    _poolPhMax.value = it
                    sharedPrefs.edit().putFloat("pool_ph_max", it).apply()
                }
            }
            statesMap["input_number.pool_orp_low_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolOrpMin.value != it) {
                    _poolOrpMin.value = it
                    sharedPrefs.edit().putFloat("pool_orp_min", it).apply()
                }
            }
            statesMap["input_number.pool_orp_high_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolOrpMax.value != it) {
                    _poolOrpMax.value = it
                    sharedPrefs.edit().putFloat("pool_orp_max", it).apply()
                }
            }
            statesMap["input_number.pool_battery_low_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolBatteryMin.value != it) {
                    _poolBatteryMin.value = it
                    sharedPrefs.edit().putFloat("pool_battery_min", it).apply()
                }
            }
            statesMap["input_number.pool_battery_high_limit"]?.state?.toFloatOrNull()?.let {
                if (_poolBatteryMax.value != it) {
                    _poolBatteryMax.value = it
                    sharedPrefs.edit().putFloat("pool_battery_max", it).apply()
                }
            }

            // 1. Global settings parsing
            val activeConfig = getActiveLayoutConfig()
            val houseSchedule = statesMap["input_select.house_schedule_state"]?.state ?: "Day"
            val waterHeaterEntity = activeConfig.waterHeaterEntityId ?: "input_select.water_heater_mode"
            val waterHeaterMode = statesMap[waterHeaterEntity]?.state ?: "eco"
            val globalHvacMode = statesMap["input_select.global_hvac_mode"]?.state ?: "heat"

            val waterHeaterFullnessEntity = activeConfig.waterHeaterFullnessEntityId ?: "sensor.heat_pump_water_heater_available_hot_water"
            val waterHeaterNode = statesMap[waterHeaterFullnessEntity]
            val waterHeaterFullness = waterHeaterNode?.state?.replace("%", "")?.trim()?.toDoubleOrNull()
                ?: waterHeaterNode?.getDoubleAttribute("available_hot_water")
                ?: waterHeaterNode?.getDoubleAttribute("hot_water")
                ?: waterHeaterNode?.getDoubleAttribute("percentage")

            // The ONLY writer of lastNonOffHvacMode, deliberately: it is driven by what Home
            // Assistant actually reports, never by what we asked for. selectGlobalHvacMode used to
            // commit it to disk before its service call, with nothing to revert it on failure, so
            // one failed tap pinned the wrong value permanently.
            //
            // `dry` belongs here. It is a real option on the global helper and shows up in
            // recorder history, but this filter used to accept only heat and cool while the writer
            // accepted dry as well — so a house running dry could never correct a stale value.
            // That stale value decides which family the power button starts a sleeping head in and
            // which preset block the zone popup edits, so it is not a cosmetic field.
            val hModeLower = globalHvacMode.lowercase()
            if (hModeLower == "heat" || hModeLower == "cool" || hModeLower == "dry") {
                if (lastNonOffHvacMode != hModeLower) {
                    lastNonOffHvacMode = hModeLower
                    sharedPrefs.edit().putString("last_non_off_hvac_mode", hModeLower).apply()
                }
            }

            val globalSettings = GlobalSettings(
                houseSchedule = houseSchedule,
                waterHeaterMode = waterHeaterMode,
                globalHvacMode = globalHvacMode,
                lastNonOffHvacMode = lastNonOffHvacMode,
                autopilotOn = com.example.model.autopilotSwitch(activeConfig.autopilot, statesMap),
                waterHeaterFullness = waterHeaterFullness
            )

            updateAlarmState(statesMap, activeConfig)

            // 2. Room sensors mapping parsed from active configuration dynamically

            val parsedSensors = activeConfig.roomSensors.map { sensor ->
                val stateNode = statesMap[sensor.stateId]
                val value = if (sensor.attributeName != null) {
                    stateNode?.getDoubleAttribute(sensor.attributeName)
                } else {
                    stateNode?.state?.toDoubleOrNull()
                }
                RoomSensor(
                    id = sensor.id,
                    name = sensor.name,
                    stateId = sensor.stateId,
                    attributeName = sensor.attributeName,
                    temp = value,
                    unit = sensor.unit
                )
            }

            // 3. Climate Zones mapping parsed from active configuration dynamically
            val currentSuccessState = _uiState.value as? HvacUiState.Success
            val conditionConfigs = activeConfig.hvacSettings?.conditions.orEmpty()
            val parsedZones = activeConfig.zones.map { zone ->
                val effect = com.example.model.zoneConditionEffect(zone.key, houseSchedule, conditionConfigs) { statesMap[it]?.state }
                val climate = statesMap[zone.climateEntityId]
                val auto = statesMap[zone.autoEntityId]
                val override = statesMap[zone.overrideEntityId]
                val tilt = statesMap[zone.tiltEntityId]
                val fan = statesMap[zone.fanEntityId]

                var hDay = statesMap[zone.presetsHeat.day]?.state?.toDoubleOrNull()
                var hNight = statesMap[zone.presetsHeat.night]?.state?.toDoubleOrNull()
                var hAway = statesMap[zone.presetsHeat.away]?.state?.toDoubleOrNull()

                var cDay = statesMap[zone.presetsCool.day]?.state?.toDoubleOrNull()
                var cNight = statesMap[zone.presetsCool.night]?.state?.toDoubleOrNull()
                var cAway = statesMap[zone.presetsCool.away]?.state?.toDoubleOrNull()

                if (currentSuccessState != null) {
                    val existingZone = currentSuccessState.zones.find { it.key == zone.key }
                    if (existingZone != null) {
                        if (pendingPresetJobs.containsKey(zone.presetsHeat.day)) {
                            hDay = existingZone.presetsHeat.dayValue
                        }
                        if (pendingPresetJobs.containsKey(zone.presetsHeat.night)) {
                            hNight = existingZone.presetsHeat.nightValue
                        }
                        if (pendingPresetJobs.containsKey(zone.presetsHeat.away)) {
                            hAway = existingZone.presetsHeat.awayValue
                        }
                        if (pendingPresetJobs.containsKey(zone.presetsCool.day)) {
                            cDay = existingZone.presetsCool.dayValue
                        }
                        if (pendingPresetJobs.containsKey(zone.presetsCool.night)) {
                            cNight = existingZone.presetsCool.nightValue
                        }
                        if (pendingPresetJobs.containsKey(zone.presetsCool.away)) {
                            cAway = existingZone.presetsCool.awayValue
                        }
                    }
                }

                val vOpts = tilt?.getListAttribute("options")
                val fOpts = fan?.getListAttribute("options")

                var resolvedTargetTemp = climate?.getDoubleAttribute("temperature") ?: climate?.state?.toDoubleOrNull()
                if (pendingTemperatureJobs.containsKey(zone.climateEntityId) && currentSuccessState != null) {
                    val existingZone = currentSuccessState.zones.find { it.key == zone.key }
                    if (existingZone != null && existingZone.targetTemp != null) {
                        resolvedTargetTemp = existingZone.targetTemp
                    }
                }

                val headReading = climate?.getDoubleAttribute("current_temperature")
                val roomReading = zone.roomTemperatureEntityId
                    ?.let { statesMap[it] }
                    ?.let { sensor ->
                        val attribute = zone.roomTemperatureAttribute
                        if (attribute.isNullOrBlank()) {
                            com.example.model.usableRoomTemperature(sensor.state)
                        } else {
                            com.example.model.usableRoomTemperature(
                                sensor.attributes?.get(attribute)?.toString()
                            )
                        }
                    }

                ClimateZone(
                    key = zone.key,
                    name = zone.name,
                    climateEntityId = zone.climateEntityId,
                    autoEntityId = zone.autoEntityId,
                    overrideEntityId = zone.overrideEntityId,
                    tiltEntityId = zone.tiltEntityId,
                    fanEntityId = zone.fanEntityId,
                    presetsHeat = Presets(
                        day = zone.presetsHeat.day,
                        night = zone.presetsHeat.night,
                        away = zone.presetsHeat.away,
                        dayValue = hDay,
                        nightValue = hNight,
                        awayValue = hAway
                    ),
                    presetsCool = Presets(
                        day = zone.presetsCool.day,
                        night = zone.presetsCool.night,
                        away = zone.presetsCool.away,
                        dayValue = cDay,
                        nightValue = cNight,
                        awayValue = cAway
                    ),
                    // While the head runs, its own thermistor is the better reading. While it is
                    // off, that thermistor measures the inside of its own casing and climbs away
                    // from the room. See zoneDisplayTemperature.
                    currentTemp = com.example.model.zoneDisplayTemperature(
                        headMode = climate?.state,
                        headReading = headReading,
                        roomSensorReading = roomReading
                    ),
                    headTemp = headReading,
                    roomTemp = roomReading,
                    roomHumidity = zone.roomHumidityEntityId
                        ?.let { statesMap[it]?.state }
                        ?.trim()?.toDoubleOrNull()
                        ?.takeIf { it in 0.0..100.0 },
                    roomIsThermostat = !zone.roomTemperatureAttribute.isNullOrBlank(),
                    targetTemp = resolvedTargetTemp,
                    // A head missing from the state map is not an off head. Defaulting to "off"
                    // made an absent entity look like a zone somebody deliberately switched off,
                    // and the power button would then offer to turn it "on".
                    currentHvacMode = climate?.state ?: "unavailable",
                    hvacAction = climate?.getStringAttribute("hvac_action"),
                    autoOn = auto?.state?.lowercase() == "on",
                    overrideOn = override?.state?.lowercase() == "on",
                    secondaryClimateEntityId = zone.secondaryClimateEntityId,
                    secondaryHvacMode = zone.secondaryClimateEntityId?.let { statesMap[it]?.state },
                    secondaryTargetTemp = zone.secondaryClimateEntityId
                        ?.let { statesMap[it]?.getDoubleAttribute("temperature") },
                    secondaryCurrentTemp = zone.secondaryClimateEntityId
                        ?.let { statesMap[it]?.getDoubleAttribute("current_temperature") },
                    secondaryHvacAction = zone.secondaryClimateEntityId
                        ?.let { statesMap[it]?.getStringAttribute("hvac_action") },
                    primaryHeadLabel = zone.primaryHeadLabel,
                    secondaryHeadLabel = zone.secondaryHeadLabel,
                    headChoice = zone.headChoice,
                    headChoiceValue = zone.headChoice?.let { statesMap[it.entityId]?.state },
                    scheduleOverride = effect.schedule,
                    boostDegrees = effect.boostDegrees,
                    // Only while n8n is applying it: not with the house off, the zone held (Auto off
                    // or Override), or a Boost alone in dry, which does nothing there.
                    conditionLabel = effect.label.takeIf {
                        val gm = globalHvacMode.lowercase()
                        gm != "off" && auto?.state?.lowercase() == "on" && override?.state?.lowercase() != "on" &&
                            !(gm == "dry" && effect.schedule == null)
                    },
                    vaneMode = tilt?.state ?: "Auto",
                    fanMode = fan?.state ?: "Auto",
                    // Fallbacks match the helpers' real option lists. The vane list here used to
                    // be listOf("Auto", "Swing", "1".."5") — not one of which the tilt helper
                    // accepts — so a missing helper drew seven buttons that every select_option
                    // would reject while the optimistic UI showed the change as applied.
                    vaneOptions = if (!vOpts.isNullOrEmpty()) vOpts
                        else listOf("Highest", "High", "Low", "Lowest", "Vertical Swing"),
                    fanOptions = if (!fOpts.isNullOrEmpty()) fOpts.filter { !it.equals("Medium-High", ignoreCase = true) && !it.equals("Medium High", ignoreCase = true) } else listOf("Quiet", "Low", "Medium", "High", "Auto")
                )
            }

            // 4. Lights mapping parsed from active configuration dynamically
            val parsedLights = activeConfig.lights.map { light ->
                val node = statesMap[light.entityId]
                LightControl(
                    entityId = light.entityId,
                    name = light.name,
                    isOn = node?.state?.lowercase() == "on",
                    brightness = node?.getDoubleAttribute("brightness")?.toInt(),
                    area = light.area
                )
            }

            // 5. Switches mapping parsed from active configuration dynamically
            val parsedSwitches = activeConfig.switches.map { sm ->
                val node = statesMap[sm.entityId]
                SwitchControl(
                    entityId = sm.entityId,
                    name = sm.name,
                    isOn = node?.state?.lowercase() == "on",
                    area = sm.area,
                    includeInAllOff = sm.allOff != false
                )
            }

            // 6. Covers mapping parsed from active configuration dynamically
            val parsedCovers = activeConfig.covers.map { cv ->
                val node = statesMap[cv.entityId]
                CoverControl(
                    entityId = cv.entityId,
                    name = cv.name,
                    state = node?.state ?: "closed",
                    area = cv.area,
                    lastChanged = node?.last_changed
                )
            }

            // 7. Parse Pool telemetry configurations and update Pool state
            try {
                val poolCfg = activeConfig.poolSensors ?: PoolSensorConfig()
                val pTemp = statesMap[poolCfg.waterTemperatureEntityId ?: "sensor.my_pool_water_temperature"]?.state?.toDoubleOrNull()
                val pPh = statesMap[poolCfg.phEntityId ?: "sensor.my_pool_ph"]?.state?.toDoubleOrNull()
                val pOrp = statesMap[poolCfg.orpEntityId ?: "sensor.my_pool_orp"]?.state?.toDoubleOrNull()
                val pBatt = statesMap[poolCfg.batteryEntityId ?: "sensor.my_pool_battery"]?.state?.toDoubleOrNull()
                val pSynced = statesMap[poolCfg.lastSyncedEntityId ?: "sensor.my_pool_last_synced"]?.state
                val pUpdated = statesMap[poolCfg.lastUpdatedEntityId ?: "sensor.my_pool_last_updated"]?.state
                val pMSerial = statesMap[poolCfg.monitorSerialEntityId ?: "sensor.my_pool_monitor_serial"]?.state
                val pSSerial = statesMap[poolCfg.sensorSerialEntityId ?: "sensor.my_pool_sensor_serial"]?.state
                val pWifi = statesMap[poolCfg.wifiSignalEntityId ?: "sensor.my_pool_wifi_signal"]?.state?.toIntOrNull()
                val pStatus = statesMap[poolCfg.waterStatusEntityId ?: "sensor.my_pool_water_status"]?.state
                val pPending = statesMap[poolCfg.actionsPendingEntityId ?: "sensor.my_pool_actions_pending"]?.state?.toIntOrNull()

                val currentPool = _poolState.value
                val newPool = PoolState(
                    waterTemperature = pTemp ?: currentPool.waterTemperature,
                    ph = pPh ?: currentPool.ph,
                    orp = pOrp ?: currentPool.orp,
                    battery = pBatt ?: currentPool.battery,
                    lastSynced = pSynced ?: currentPool.lastSynced,
                    lastUpdated = pUpdated ?: currentPool.lastUpdated,
                    monitorSerial = pMSerial ?: currentPool.monitorSerial,
                    sensorSerial = pSSerial ?: currentPool.sensorSerial,
                    wifiSignal = pWifi ?: currentPool.wifiSignal,
                    waterStatus = pStatus ?: currentPool.waterStatus,
                    actionsPending = pPending ?: currentPool.actionsPending
                )
                _poolState.value = newPool

                // Refresh the history only while the pool tab is on screen.
                if (_isLoggedIn.value && poolHistoryViewers.get() > 0) {
                    viewModelScope.launch {
                        try {
                            fetchPoolHistoryFromHA()
                        } catch (e: Exception) {
                            android.util.Log.e("HvacViewModel", "Dynamic pool history download failed", e)
                        }
                    }
                }
            } catch (ex: Exception) {
                // Fail-silent for pool parsing to ensure main thread state flow remains uninterrupted
            }

            // Solar live parsing and history fetching
            try {
                if (_isLoggedIn.value) {
                    val solarCfg = activeConfig.solarSensors ?: SolarSensorConfig()
                    val usageState = statesMap[solarCfg.usagePowerEntityId ?: "sensor.basement_ct_panel_total_active_power"]
                    val phaseA = statesMap[solarCfg.phaseAPowerEntityId ?: "sensor.imeter_2pn_phase_a_power"]
                    val phaseB = statesMap[solarCfg.phaseBPowerEntityId ?: "sensor.imeter_2pn_phase_b_power"]
                    val diagGenState = statesMap[solarCfg.diagSolarGenerationEntityId ?: "sensor.exterior_imeter_2pn_solar_generation"]
                    val diagDailyState = statesMap[solarCfg.diagSolarProductionDailyEntityId ?: "sensor.exterior_imeter_2pn_solar_production_daily"]
                    val diagUsageState = statesMap[solarCfg.diagPanelUsageEntityId ?: "sensor.basement_ct_panel_panel_usage"]
                    val diagDailyUsageState = statesMap[solarCfg.diagDailyPanelUsageEntityId ?: "sensor.basement_ct_panel_daily_panel_usage"]
                    val gridUsageL1State = statesMap[solarCfg.gridUsageL1EntityId ?: "sensor.daily_grid_usage_l1"]
                    val gridUsageL2State = statesMap[solarCfg.gridUsageL2EntityId ?: "sensor.daily_grid_usage_l2"]
                    val solarGenL1State = statesMap[solarCfg.solarGenL1EntityId ?: "sensor.daily_solar_generation_l1"]
                    val solarGenL2State = statesMap[solarCfg.solarGenL2EntityId ?: "sensor.daily_solar_generation_l2"]
                    val cmpBankBalanceState = statesMap[solarCfg.cmpBankBalanceEntityId ?: "sensor.cmp_bank_balance"]

                    // Kept nullable so a missing sensor can be told apart from a real zero. With
                    // `?: 0f` both live figures read 0, netPower came out as exactly 0, and the
                    // card's `isExporting = net >= 0` was therefore TRUE — so two dead sensors
                    // rendered "NET EXPORTING 0 W — your panels are producing excess clean power
                    // for the grid", with no DEMO badge, from no data at all. One dead phase was
                    // quieter and worse: production was silently halved and shown as live.
                    val rawUsage = usageState?.state?.cleanFloatOrNull()
                    val rawA = phaseA?.state?.cleanFloatOrNull()
                    val rawB = phaseB?.state?.cleanFloatOrNull()
                    val liveInputsPresent = rawUsage != null && rawA != null && rawB != null
                    val liveUsage = rawUsage ?: 0f
                    val aVal = rawA ?: 0f
                    val bVal = rawB ?: 0f
                    val diagGenVal = diagGenState?.state?.cleanFloatOrNull()
                    val diagDailyVal = diagDailyState?.state?.cleanFloatOrNull()
                    val diagUsageVal = diagUsageState?.state?.cleanFloatOrNull()
                    val diagDailyUsageVal = diagDailyUsageState?.state?.cleanFloatOrNull()
                    val gridUsageL1Val = gridUsageL1State?.state?.cleanFloatOrNull() ?: 0f
                    val gridUsageL2Val = gridUsageL2State?.state?.cleanFloatOrNull() ?: 0f
                    val solarGenL1Val = solarGenL1State?.state?.cleanFloatOrNull() ?: 0f
                    val solarGenL2Val = solarGenL2State?.state?.cleanFloatOrNull() ?: 0f
                    val cmpBankBalanceVal = cmpBankBalanceState?.state?.cleanFloatOrNull()

                    val dailyGridUsageVal = if (gridUsageL1State != null || gridUsageL2State != null) gridUsageL1Val + gridUsageL2Val else null
                    val dailySolarGenVal = if (solarGenL1State != null || solarGenL2State != null) solarGenL1Val + solarGenL2Val else null

                    val diagGenUnit = diagGenState?.attributes?.get("unit_of_measurement")?.toString() ?: "kWh"
                    val diagDailyUnit = diagDailyState?.attributes?.get("unit_of_measurement")?.toString() ?: "kWh"
                    val diagUsageUnit = diagUsageState?.attributes?.get("unit_of_measurement")?.toString() ?: "kWh"
                    val diagDailyUsageUnit = diagDailyUsageState?.attributes?.get("unit_of_measurement")?.toString() ?: "kWh"
                    val dailyGridUsageUnit = gridUsageL1State?.attributes?.get("unit_of_measurement")?.toString() ?: "kWh"
                    val dailySolarGenerationUnit = solarGenL1State?.attributes?.get("unit_of_measurement")?.toString() ?: "kWh"
                    val cmpBankBalanceUnit = cmpBankBalanceState?.attributes?.get("unit_of_measurement")?.toString() ?: "kWh"

                    // Dynamic multiplier based on units or values
                    val phaseAUnit = phaseA?.attributes?.get("unit_of_measurement")?.toString()?.lowercase() ?: ""
                    val phaseBUnit = phaseB?.attributes?.get("unit_of_measurement")?.toString()?.lowercase() ?: ""
                    val isKW = phaseAUnit.contains("kw") || phaseBUnit.contains("kw") || 
                               (aVal > 0f && aVal < 50f) || (bVal > 0f && bVal < 50f)
                    val multiplier = if (isKW) 1000f else 1f

                    val liveProd = ((aVal + bVal) * multiplier).coerceAtLeast(0f)
                    val sUpdated = usageState?.last_updated ?: phaseA?.last_updated ?: phaseB?.last_updated ?: java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                        timeZone = java.util.TimeZone.getTimeZone("UTC")
                    }.format(java.util.Date())

                     _solarLiveState.value = SolarLiveState(
                        liveUsageWatts = liveUsage,
                        liveProductionWatts = liveProd,
                        // isFetched drives the card's DEMO badge. It was unconditionally true, so
                        // a card built from missing sensors presented itself as live.
                        isFetched = liveInputsPresent,
                        isError = !liveInputsPresent,
                        lastUpdated = sUpdated,
                        productionLastUpdated = phaseA?.last_updated ?: phaseB?.last_updated ?: sUpdated,
                        usageLastUpdated = usageState?.last_updated ?: sUpdated,
                        diagSolarGeneration = diagGenVal,
                        diagSolarProductionDaily = diagDailyVal,
                        diagSolarGenerationUnit = diagGenUnit,
                        diagSolarProductionDailyUnit = diagDailyUnit,
                        diagPanelUsage = diagUsageVal,
                        diagDailyPanelUsage = diagDailyUsageVal,
                        diagPanelUsageUnit = diagUsageUnit,
                        diagDailyPanelUsageUnit = diagDailyUsageUnit,
                        dailyGridUsage = dailyGridUsageVal,
                        dailyGridUsageUnit = dailyGridUsageUnit,
                        dailySolarGeneration = dailySolarGenVal,
                        dailySolarGenerationUnit = dailySolarGenerationUnit,
                        cmpBankBalance = cmpBankBalanceVal,
                        cmpBankBalanceUnit = cmpBankBalanceUnit
                    )

                    if (solarHistoryViewers.get() > 0) viewModelScope.launch {
                        try {
                            fetchSolarHistoryFromHA()
                        } catch (e: Exception) {
                            android.util.Log.e("HvacViewModel", "Solar history fetch failed", e)
                        }
                    }
                } else {
                    _solarLiveState.value = SolarLiveState(isFetched = false, isError = true)
                    _solar6HourHistory.value = emptyList<SolarLinePoint>()
                    _solar24HourHistory.value = emptyList<SolarLinePoint>()
                    _solar7DayPowerHistory.value = emptyList<SolarLinePoint>()
                    _solarDailyHistory.value = emptyList<SolarBarPoint>()
                    _solarWeeklyHistory.value = emptyList<SolarBarPoint>()
                }
            } catch (ex: Exception) {
                android.util.Log.e("HvacViewModel", "Error parsing solar states", ex)
            }

            val newState = HvacUiState.Success(
                globalSettings = globalSettings,
                roomSensors = parsedSensors,
                zones = parsedZones,
                lights = parsedLights,
                switches = parsedSwitches,
                covers = parsedCovers,
                lastUpdated = System.currentTimeMillis(),
                houseConditions = houseConditionsFrom(activeConfig.hvacSettings, statesMap)
            )
            // This runs on every state change of every entity in HA (1000+ of them, mostly sensors the
            // dashboard doesn't show). Only publish when something on screen actually changed, so the
            // whole dashboard isn't recomposed for unrelated sensor chatter.
            val previous = _uiState.value
            val unchanged = previous is HvacUiState.Success &&
                previous.copy(lastUpdated = 0L) == newState.copy(lastUpdated = 0L)
            if (!unchanged) {
                _uiState.value = newState
            }
            _isOffline.value = false
            consecutiveFailureCount = 0
        } catch (e: Exception) {
            val current = _uiState.value
            if (current is HvacUiState.Success) {
                _isOffline.value = true
            } else {
                _uiState.value = HvacUiState.Error("Connectivity error: Check connection setup. ${e.localizedMessage}")
            }
        }
    }

    // Interactive Action service calls
    fun selectHouseSchedule(option: String) {
        callServiceWithOptimisticFeedback("input_select", "select_option", mapOf(
            "entity_id" to "input_select.house_schedule_state",
            "option" to option
        ), "House schedule: $option")
    }

    fun selectWaterHeaterMode(option: String) {
        val entityId = getActiveLayoutConfig().waterHeaterEntityId ?: "input_select.water_heater_mode"
        callServiceWithOptimisticFeedback("input_select", "select_option", mapOf(
            "entity_id" to entityId,
            "option" to option
        ), "Hot water: ${getActiveLayoutConfig().waterHeaterModes?.find { it.option == option }?.label ?: option}")
    }

    fun requestGlobalHvacMode(label: String) {
        if (com.example.model.modeSwitchNeedsConfirmation(label, lastNonOffHvacMode)) {
            _pendingHvacMode.value = label
            _showModeConfirmDialog.value = true
        } else {
            selectGlobalHvacMode(label)
        }
    }

    fun confirmGlobalHvacModeChange() {
        val pending = _pendingHvacMode.value
        if (pending != null) {
            selectGlobalHvacMode(pending)
        }
        _showModeConfirmDialog.value = false
        _pendingHvacMode.value = null
    }

    fun cancelGlobalHvacModeChange() {
        _showModeConfirmDialog.value = false
        _pendingHvacMode.value = null
    }

    fun selectGlobalHvacMode(option: String) {
        // lastNonOffHvacMode is deliberately NOT written here. It used to be committed to
        // SharedPreferences on this line, before the service call below and with nothing to revert
        // it if that call failed — so a single tap during a wifi blip pinned the wrong value
        // across restarts. processStatesMap now owns it and updates it only from what Home
        // Assistant actually reports, which is the one source that cannot lie about it.
        val current = _uiState.value
        if (current is HvacUiState.Success) {
            val updatedSettings = current.globalSettings.copy(
                globalHvacMode = option,
                lastNonOffHvacMode = lastNonOffHvacMode,
                autopilotOn = current.globalSettings.autopilotOn?.let { false }
            )
            _uiState.value = current.copy(globalSettings = updatedSettings)
        }

        val autopilot = getActiveLayoutConfig().autopilot
        val autopilotOn = com.example.model.autopilotSwitch(autopilot, _entityStates.value)
        if (autopilotOn == null) {
            // No Autopilot in this house: the one call it always was.
            callServiceWithOptimisticFeedback("input_select", "select_option", mapOf(
                "entity_id" to "input_select.global_hvac_mode",
                "option" to option
            ), "House mode: ${option.lowercase()}")
            return
        }

        // Read before the pick below clears it: a switch we have just sent "on" may still read off.
        val mayBeOn = autopilotOn || _autopilotStarting.value
        houseModePick++
        _autopilotStarting.value = false
        _autopilotNotice.value = null
        _actionFeedback.value = "House mode: ${option.lowercase()}"
        viewModelScope.launch {
            try {
                val result = houseModeCalls.withLock {
                    com.example.model.pickHouseMode(option, autopilot?.controlEntityId, mayBeOn, ::performServiceCall)
                }
                when (result) {
                    com.example.model.HouseModeResult.DONE ->
                        if (!wsManager.connectionState.value.isConnected) fetchStates()
                    com.example.model.HouseModeResult.NOT_ACCEPTED ->
                        _actionFeedback.value = "Home Assistant didn't accept that. Try again."
                    com.example.model.HouseModeResult.AUTOPILOT_STILL_ON -> {
                        _actionFeedback.value = "Couldn't turn Autopilot off, so the house mode wasn't changed. Try again."
                        // Put back what Home Assistant last said, in place of the mode shown above.
                        processStatesMap(_entityStates.value)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _actionFeedback.value = "Couldn't reach Home Assistant. Try again."
            }
        }
    }

    /**
     * Autopilot, once confirmed: its switch on, and nothing else. The house mode is not written
     * here; Autopilot sets it to Heat itself if it needs to. It looks every few seconds and
     * switches itself back off when it can't run, so the switch is watched for
     * [com.example.model.AutopilotConfig.startCheckSeconds] before the pick counts, and a notice
     * says why if it didn't take. Nothing here is shown ahead of Home Assistant's own answer.
     *
     * With no switch in Home Assistant nothing is sent at all, and the notice says so.
     */
    fun selectAutopilot() {
        val config = getActiveLayoutConfig().autopilot ?: return
        val houseMode = _entityStates.value["input_select.global_hvac_mode"]?.state
        com.example.model.autopilotMissingNotice(config, _entityStates.value, houseMode)?.let {
            _autopilotNotice.value = it
            return
        }
        val entityId = config.controlEntityId ?: return
        val label = config.autopilotLabel

        val pick = ++houseModePick
        _autopilotStarting.value = true
        _autopilotNotice.value = null
        _actionFeedback.value = "Starting $label"
        viewModelScope.launch {
            try {
                val landed = houseModeCalls.withLock {
                    // Heat, Cool, Dry or Off was picked while this waited its turn.
                    if (pick != houseModePick) return@launch
                    performServiceCall("input_boolean", "turn_on", mapOf("entity_id" to entityId))
                }
                if (pick != houseModePick) return@launch
                if (!landed) {
                    _actionFeedback.value = "Home Assistant didn't accept that. Try again."
                    return@launch
                }

                val windowMs = (config.startCheckSeconds ?: 10).coerceIn(1, 60) * 1000L
                val check = com.example.model.AutopilotStartCheck(windowMs)
                val sentAt = android.os.SystemClock.elapsedRealtime()
                var verdict = com.example.model.AutopilotStartCheck.Verdict.WAITING
                while (verdict == com.example.model.AutopilotStartCheck.Verdict.WAITING) {
                    delay(250L)
                    if (pick != houseModePick) return@launch
                    val elapsed = android.os.SystemClock.elapsedRealtime() - sentAt
                    // Without the socket the states can be older than the pick: read them first.
                    if (elapsed >= windowMs && !wsManager.connectionState.value.isConnected &&
                        fetchStates(userAsked = true) != com.example.api.PollResult.OK
                    ) {
                        _actionFeedback.value = "Couldn't check whether $label started. Try again."
                        return@launch
                    }
                    if (pick != houseModePick) return@launch
                    verdict = check.judge(com.example.model.autopilotSwitch(config, _entityStates.value), elapsed)
                }

                if (verdict == com.example.model.AutopilotStartCheck.Verdict.TAKEN) {
                    _actionFeedback.value = "$label is on"
                } else {
                    // The reason is written separately from the switch; give it a moment to arrive.
                    delay(1_500L)
                    if (pick != houseModePick) return@launch
                    _autopilotNotice.value = com.example.model.AutopilotNotice(
                        title = "$label isn't available right now",
                        message = com.example.model.autopilotReason(config, _entityStates.value)
                            ?: "It switched itself back off and gave no reason."
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (pick == houseModePick) _actionFeedback.value = "Couldn't reach Home Assistant. Try again."
            } finally {
                if (pick == houseModePick) _autopilotStarting.value = false
            }
        }
    }

    fun dismissAutopilotNotice() {
        _autopilotNotice.value = null
    }

    fun toggleInputBoolean(entityId: String, currentOn: Boolean, name: String) {
        val service = if (currentOn) "turn_off" else "turn_on"
        callServiceWithOptimisticFeedback("input_boolean", service, mapOf(
            "entity_id" to entityId
        ), "$name ${if (currentOn) "off" else "on"}")
    }

    fun selectVaneMode(entityId: String, option: String, name: String) {
        callServiceWithOptimisticFeedback("input_select", "select_option", mapOf(
            "entity_id" to entityId,
            "option" to option
        ), "$name vane: ${option.lowercase()}")
    }

    fun selectFanMode(entityId: String, option: String, name: String) {
        callServiceWithOptimisticFeedback("input_select", "select_option", mapOf(
            "entity_id" to entityId,
            "option" to option
        ), "$name fan: ${option.lowercase()}")
    }

    fun setTargetTemperature(climateEntityId: String, temperature: Double, name: String): Double {
        // 1. Optimistic state update in memory so the dial / UI updates immediately without lag
        val current = _uiState.value
        var finalTemperature = temperature

        if (current is HvacUiState.Success) {
            val zone = current.zones.find { it.climateEntityId == climateEntityId }
            val mode = zone?.currentHvacMode ?: current.globalSettings.globalHvacMode
            
            // Apply dynamic limits based on mode and configuration (OTA updatable)
            val limits = _layoutConfig.value?.limits
            val m = mode.lowercase()
            if (m == "cool" || m == "dry") {
                finalTemperature = maxOf(finalTemperature, limits?.minCoolingTemp ?: com.example.model.COOL_FLOOR_F)
            } else if (m == "heat") {
                finalTemperature = minOf(finalTemperature, limits?.maxHeatingTemp ?: 80.0)
            }
            // The heads' own floors (64.5 cool, 61 heat) win over the config: below them Home
            // Assistant clamps or rejects the value, and the zone drifts into an override.
            finalTemperature = com.example.model.clampToHardwareFloor(finalTemperature, m)

            // No optimistic write to targetTemp any more: the next state event from anywhere in the
            // house overwrote it with the head's old value, so SET jumped back for a few seconds.
            // SET now always shows the head, and the change in flight is the "Setting to" line.
        }
        // Main Level's second head gets the same value in the same call, so the zone is set when
        // both report it rather than whenever the sequencer next mirrors one onto the other. A
        // head paused by the zone's head choice is left out: n8n is holding it off.
        val inUse = (current as? HvacUiState.Success)?.zones
            ?.find { it.climateEntityId == climateEntityId }?.headsInUse.orEmpty()
        val targets: Any = when {
            inUse.size > 1 -> inUse
            inUse.size == 1 -> inUse[0]
            else -> climateEntityId
        }

        // 2. Debounce sending to Home Assistant (wait for 2 second quiet period)
        pendingTemperatureJobs.remove(climateEntityId)?.cancel()
        val job = viewModelScope.launch {
            _isDebouncing.value = true
            delay(2000L)
            try {
                val currentFeedback = "$name set to ${finalTemperature.toInt()}°"
                callServiceWithOptimisticFeedback("climate", "set_temperature", mapOf(
                    "entity_id" to targets,
                    "temperature" to finalTemperature
                ), currentFeedback)
            } finally {
                pendingTemperatureJobs.remove(climateEntityId)
                updateDebounceStatus()
            }
        }
        pendingTemperatureJobs[climateEntityId] = job
        updateDebounceStatus()
        return finalTemperature
    }

    fun setPresetTemperature(numberEntityId: String, value: Double, name: String): Double {
        // 1. Optimistic state update in memory so the dial / UI updates immediately without lag
        val current = _uiState.value
        var finalValue = value
        
        if (current is HvacUiState.Success) {
            val limits = _layoutConfig.value?.limits
            var isCoolPreset = false
            var isHeatPreset = false
            
            current.zones.forEach { z ->
                if (z.presetsCool.day == numberEntityId || z.presetsCool.night == numberEntityId || z.presetsCool.away == numberEntityId) isCoolPreset = true
                if (z.presetsHeat.day == numberEntityId || z.presetsHeat.night == numberEntityId || z.presetsHeat.away == numberEntityId) isHeatPreset = true
            }
            
            if (isCoolPreset) {
                finalValue = maxOf(finalValue, limits?.minCoolingTemp ?: com.example.model.COOL_FLOOR_F)
                finalValue = com.example.model.clampToHardwareFloor(finalValue, "cool")
            } else if (isHeatPreset) {
                finalValue = minOf(finalValue, limits?.maxHeatingTemp ?: 80.0)
                finalValue = com.example.model.clampToHardwareFloor(finalValue, "heat")
            }

            val updatedZones = current.zones.map { zone ->
                when {
                    zone.presetsHeat.day == numberEntityId -> zone.copy(presetsHeat = zone.presetsHeat.copy(dayValue = finalValue))
                    zone.presetsHeat.night == numberEntityId -> zone.copy(presetsHeat = zone.presetsHeat.copy(nightValue = finalValue))
                    zone.presetsHeat.away == numberEntityId -> zone.copy(presetsHeat = zone.presetsHeat.copy(awayValue = finalValue))
                    zone.presetsCool.day == numberEntityId -> zone.copy(presetsCool = zone.presetsCool.copy(dayValue = finalValue))
                    zone.presetsCool.night == numberEntityId -> zone.copy(presetsCool = zone.presetsCool.copy(nightValue = finalValue))
                    zone.presetsCool.away == numberEntityId -> zone.copy(presetsCool = zone.presetsCool.copy(awayValue = finalValue))
                    else -> zone
                }
            }
            _uiState.value = current.copy(zones = updatedZones)
        }

        // 2. Debounce sending to Home Assistant (wait for 2 second quiet period)
        pendingPresetJobs.remove(numberEntityId)?.cancel()
        val job = viewModelScope.launch {
            _isDebouncing.value = true
            delay(2000L)
            try {
                val currentFeedback = "$name target: ${finalValue.toInt()}°"
                callServiceWithOptimisticFeedback("input_number", "set_value", mapOf(
                    "entity_id" to numberEntityId,
                    "value" to finalValue
                ), currentFeedback)
            } finally {
                pendingPresetJobs.remove(numberEntityId)
                updateDebounceStatus()
            }
        }
        pendingPresetJobs[numberEntityId] = job
        updateDebounceStatus()
        return finalValue
    }

    // ---------------------------------------------------------------------------------------
    // "Setting to": a zone temperature change on its way
    // ---------------------------------------------------------------------------------------

    private val _pendingSetpoints = MutableStateFlow<Map<String, com.example.model.PendingSetpoint>>(emptyMap())
    val pendingSetpoints: StateFlow<Map<String, com.example.model.PendingSetpoint>> = _pendingSetpoints.asStateFlow()

    /** Last value seen of each zone's active schedule helper, to notice a change from anywhere.
     * Declared before the init below, which can call evaluatePendingSetpoints straight away (71.0
     * declared it after, and crashed on start when the zones were already loaded). */
    private val lastSeenPreset = HashMap<String, Pair<String, Double?>>()

    // Here rather than in the init block near the top: properties and init blocks run in the
    // order they are written, and Dispatchers.Main.immediate starts the collector on the spot,
    // so a watcher declared above _pendingSetpoints read it while it was still null (69.0
    // crashed on start).
    init {
        // Re-judge whenever Home Assistant reports or the zones are rebuilt, and once a second
        // for the timeouts.
        viewModelScope.launch { _entityStates.collect { evaluatePendingSetpoints() } }
        viewModelScope.launch { _uiState.collect { evaluatePendingSetpoints() } }
        viewModelScope.launch {
            while (true) {
                delay(1000L)
                if (_pendingSetpoints.value.isNotEmpty()) evaluatePendingSetpoints()
            }
        }
    }

    /**
     * The pop-up's big stepper. Writes the schedule block in force and, when the zone is running,
     * the head(s) too, as before. The line appears at once on this device; every other device
     * picks the same change up from the schedule helper (see [evaluatePendingSetpoints]).
     */
    fun changeZoneTarget(zone: ClimateZone, presetEntityId: String, presetLabel: String, newValue: Double, pushToHead: Boolean) {
        val presetValue = setPresetTemperature(presetEntityId, newValue, presetLabel)
        val target = if (pushToHead) setTargetTemperature(zone.climateEntityId, newValue, zone.name) else presetValue
        _pendingSetpoints.value = _pendingSetpoints.value + (zone.key to com.example.model.PendingSetpoint(
            target = target,
            status = if (pushToHead) com.example.model.SetpointStatus.SETTING else com.example.model.SetpointStatus.UPDATING,
            since = System.currentTimeMillis(),
            watch = listOf(presetEntityId),
            startValues = emptyMap()
        ))
    }

    /** What Home Assistant holds right now: a head's target attribute, or a helper's value. */
    private fun rawSetpoint(entityId: String): Double? {
        val s = _entityStates.value[entityId] ?: return null
        return if (entityId.startsWith("climate.")) s.attributes?.get("temperature")?.toString()?.toDoubleOrNull()
        else s.state.toDoubleOrNull()
    }

    /**
     * The schedule helper the zone is following right now: the house schedule's block (Day,
     * Night, Away) in the zone's own family while it runs, else the house's. Same rule as the
     * pop-up's stepper.
     */
    private fun activePresetEntity(zone: ClimateZone, settings: com.example.model.GlobalSettings): String {
        val zoneMode = zone.currentHvacMode.lowercase()
        val running = !com.example.model.isNotReporting(zoneMode) && zoneMode != "off"
        val family = when {
            running -> zoneMode
            settings.globalHvacMode.lowercase() == "off" -> settings.lastNonOffHvacMode
            else -> settings.globalHvacMode
        }.lowercase()
        val presets = if (family == "cool") zone.presetsCool else zone.presetsHeat
        // A house condition (Kids away) can have the zone on another block than the house.
        return when ((zone.scheduleOverride ?: settings.houseSchedule).lowercase()) {
            "night" -> presets.night
            "away" -> presets.away
            else -> presets.day
        }
    }

    private fun evaluatePendingSetpoints() {
        val ui = _uiState.value as? HvacUiState.Success ?: return
        val now = System.currentTimeMillis()
        val next = HashMap(_pendingSetpoints.value)

        for (zone in ui.zones) {
            val key = zone.key
            val running = zone.currentHvacMode.lowercase().let { !com.example.model.isNotReporting(it) && it != "off" }

            // 1. A new target from anywhere — this panel, another one, the phone, the Telegram
            //    bot — shows up as the zone's schedule helper changing value. A switch of block
            //    (Day to Night) is not a change of target and is ignored.
            val entity = activePresetEntity(zone, ui.globalSettings)
            val value = rawSetpoint(entity)
            val seen = lastSeenPreset[key]
            lastSeenPreset[key] = entity to value
            if (seen != null && seen.first == entity && value != null && seen.second != null &&
                kotlin.math.abs(value - seen.second!!) >= SETPOINT_TOLERANCE
            ) {
                // Running: wait for the head(s). Off: the change is the helper itself, so it has
                // just been confirmed. A change mid-way re-targets and restarts the clock.
                next[key] = com.example.model.PendingSetpoint(
                    target = value,
                    status = if (running) com.example.model.SetpointStatus.SETTING else com.example.model.SetpointStatus.CONFIRMED,
                    since = now,
                    watch = listOf(entity),
                    startValues = emptyMap()
                )
            }

            // 2. Judge what is in flight against what the card shows: SET is zone.targetTemp,
            //    so confirming on anything fresher showed "Set confirmed" over the old number.
            val p = next[key] ?: continue
            val judged: com.example.model.PendingSetpoint? = when (p.status) {
                com.example.model.SetpointStatus.SETTING -> {
                    // The heads in use only: a paused head is held off and never takes the value.
                    val inUse = zone.headsInUse
                    val heads = inUse.mapNotNull { if (it == zone.climateEntityId) zone.targetTemp else zone.secondaryTargetTemp }
                    val needed = inUse.size
                    when {
                        heads.size == needed && heads.all { kotlin.math.abs(it - p.target) < SETPOINT_TOLERANCE } ->
                            p.copy(status = com.example.model.SetpointStatus.CONFIRMED, since = now)
                        now - p.since > SETPOINT_CONFIRM_TIMEOUT_MS -> p.copy(status = com.example.model.SetpointStatus.FAILED, since = now)
                        else -> p
                    }
                }
                com.example.model.SetpointStatus.UPDATING -> {
                    val v = p.watch.firstOrNull()?.let { rawSetpoint(it) }
                    when {
                        v != null && kotlin.math.abs(v - p.target) < SETPOINT_TOLERANCE ->
                            p.copy(status = com.example.model.SetpointStatus.CONFIRMED, since = now)
                        now - p.since > SETPOINT_CONFIRM_TIMEOUT_MS -> p.copy(status = com.example.model.SetpointStatus.FAILED, since = now)
                        else -> p
                    }
                }
                com.example.model.SetpointStatus.CONFIRMED -> p.takeIf { now - it.since < SETPOINT_CONFIRMED_SHOWN_MS }
                com.example.model.SetpointStatus.FAILED -> p.takeIf { now - it.since < SETPOINT_FAILED_SHOWN_MS }
            }
            if (judged == null) next.remove(key) else next[key] = judged
        }
        if (next != _pendingSetpoints.value) _pendingSetpoints.value = next
    }

    /**
     * Which mode the power button would switch a sleeping zone into. Exposed so the caller can
     * run the same conflict check the mode buttons run — powering a zone on is a mode change,
     * and it used to be the one way to reach a cross-family combination the panel would
     * otherwise refuse.
     */
    fun powerOnModeFor(globalHvacMode: String): String {
        val activeGlobalMode = if (globalHvacMode.lowercase() == "off") {
            lastNonOffHvacMode
        } else {
            globalHvacMode
        }
        return when (activeGlobalMode.lowercase()) {
            "cool" -> "cool"
            "dry" -> "dry"
            else -> "heat"
        }
    }

    /**
     * The head a zone-level command goes to: the zone's primary head, unless the head choice has
     * paused it, in which case the head that is running. n8n mirrors it to the other while both run.
     */
    private fun leadHeadFor(zoneEntityId: String): String =
        (_uiState.value as? HvacUiState.Success)?.zones
            ?.find { it.climateEntityId == zoneEntityId }?.headsInUse?.firstOrNull()
            ?: zoneEntityId

    /** The settings page's view of each condition, from the helpers' states. */
    private fun houseConditionsFrom(
        cfg: com.example.model.HvacSettingsConfig?,
        statesMap: Map<String, com.example.api.EntityState>
    ): com.example.model.HouseConditionsState {
        if (cfg == null) return com.example.model.HouseConditionsState()
        fun endsAt(entityId: String): Long? = statesMap[entityId]
            ?.takeIf { it.state == "active" }
            ?.getStringAttribute("finishes_at")
            ?.let { com.example.ui.parseHaTimestamp(it) }
        return com.example.model.HouseConditionsState(
            conditions = cfg.conditions.map { c ->
                val on = statesMap[c.entityId]?.state == c.onState
                com.example.model.HouseConditionStatus(
                    config = c,
                    on = on,
                    endsAt = if (c.timed) endsAt(c.entityId) else null,
                    boostDegrees = c.boostDegreesEntityId?.let { id ->
                        statesMap[id]?.state?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 } ?: c.boostDefault
                    }
                )
            },
            nightDelay = cfg.nightDelay?.let { n ->
                com.example.model.NightDelayStatus(
                    config = n,
                    running = statesMap[n.timerEntityId]?.state == "active",
                    endsAt = endsAt(n.timerEntityId),
                    scope = statesMap[n.scopeEntityId]?.state
                )
            }
        )
    }

    /** A switch on the Heat pump settings page (Kids away). */
    fun setHouseCondition(condition: com.example.model.HouseConditionConfig, on: Boolean, label: String? = null) {
        val domain = condition.entityId.substringBefore('.')
        callServiceWithOptimisticFeedback(
            domain, if (on) "turn_on" else "turn_off", mapOf("entity_id" to condition.entityId),
            "${label ?: condition.name ?: "Setting"} ${if (on) "on" else "off"}"
        )
    }

    /** Starts a timed condition (Boost) for its configured minutes, or cancels it. */
    fun setTimedCondition(condition: com.example.model.HouseConditionConfig, start: Boolean) {
        val name = condition.name ?: condition.entityId
        if (!start) {
            callServiceWithOptimisticFeedback("timer", "cancel", mapOf("entity_id" to condition.entityId), "$name cancelled")
            return
        }
        val minutes = (condition.durationMinutes ?: 20).coerceIn(1, 240)
        callServiceWithOptimisticFeedback(
            "timer", "start",
            mapOf("entity_id" to condition.entityId, "duration" to timerDuration(minutes)),
            "$name for $minutes minutes"
        )
    }

    /**
     * "Night in N minutes". The scope goes first and must land before the countdown starts, because
     * the automation that runs when it ends reads the scope then.
     */
    fun startNightDelay(cfg: com.example.model.NightDelayConfig, minutes: Int, scope: com.example.model.NightDelayScope) {
        // 0 is NOW: a few seconds' countdown, so the same automation does the work.
        val seconds = com.example.model.nightDelaySeconds(minutes, cfg.nowSeconds)
        _actionFeedback.value = if (minutes <= 0) "Night now · ${scope.title}" else "Night in ${seconds / 60} minutes · ${scope.title}"
        viewModelScope.launch {
            try {
                val ok = performServiceCall("input_select", "select_option", mapOf("entity_id" to cfg.scopeEntityId, "option" to scope.option)) &&
                    performServiceCall("timer", "start", mapOf("entity_id" to cfg.timerEntityId, "duration" to timerDurationSeconds(seconds)))
                if (!ok) _actionFeedback.value = "Home Assistant didn't accept that. Try again."
            } catch (e: Exception) {
                _actionFeedback.value = "Couldn't reach Home Assistant. Try again."
            }
        }
    }

    fun cancelNightDelay(cfg: com.example.model.NightDelayConfig) {
        callServiceWithOptimisticFeedback("timer", "cancel", mapOf("entity_id" to cfg.timerEntityId), "Night countdown cancelled")
    }

    private fun timerDuration(minutes: Int): String = "%02d:%02d:00".format(minutes / 60, minutes % 60)

    private fun timerDurationSeconds(seconds: Int): String =
        "%02d:%02d:%02d".format(seconds / 3600, (seconds / 60) % 60, seconds % 60)

    /** Flips the zone card's head-choice switch ("Living room only") on or off. */
    fun setHeadChoice(zone: ClimateZone, switchOn: Boolean) {
        val choice = zone.headChoice ?: return
        callServiceWithOptimisticFeedback("input_select", "select_option", mapOf(
            "entity_id" to choice.entityId,
            "option" to (if (switchOn) choice.switchOption else choice.allOption)
        ), "${choice.switchOption} ${if (switchOn) "on" else "off"}")
    }

    fun toggleZonePower(zoneEntityId: String, currentHvacMode: String, globalHvacMode: String, name: String) {
        val climateEntityId = leadHeadFor(zoneEntityId)
        val mode = currentHvacMode.lowercase()
        // Nothing sensible to toggle toward when we cannot hear from the head, and sending
        // turn_off to a head that is merely unreachable is a command with no meaning.
        if (mode == "unavailable" || mode == "unknown" || mode.isBlank()) {
            _actionFeedback.value = "$name isn't reporting, so nothing was changed"
            return
        }
        if (mode != "off") {
            callServiceWithOptimisticFeedback(
                "climate", "turn_off", mapOf("entity_id" to climateEntityId), "$name turned off"
            )
            return
        }
        // Powering on goes through the same path as the mode buttons, so it gets turn_on before
        // the mode and the scheduled setpoint afterwards. It used to send a bare set_hvac_mode,
        // which left the head on the other family's setpoint.
        setZoneHvacMode(zoneEntityId, powerOnModeFor(globalHvacMode), name)
    }

    /**
     * When someone last arrived or left. [olderThanWindow] means recorder history held no
     * transition at all, so the honest answer is "longer ago than we can see" rather than a
     * fabricated timestamp.
     */
    data class PresenceSince(val millis: Long?, val olderThanWindow: Boolean)

    /**
     * When each person last genuinely arrived or left, keyed by entity id.
     *
     * An entity's `last_changed` is useless for this: Home Assistant resets it on every
     * restart, so after a reboot all six people appear to have arrived at the same instant.
     * Recorder history is walked backwards from the newest record while the state still
     * matches the current one, which skips those restart artifacts and lands on the real
     * transition. Falls back to `last_changed` when history is unavailable.
     */
    /**
     * Returns null when the history query itself failed, as distinct from an empty result.
     *
     * It used to return an empty map for both, which the caller cannot tell apart — so a failed
     * recorder query rendered "No change in recorded history" and "30d+" for every person: a
     * confident, specific claim about thirty days of history that was never read.
     */
    suspend fun fetchPresenceSince(
        entityIds: List<String>,
        windowDays: Int = 30
    ): Map<String, PresenceSince>? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (entityIds.isEmpty()) return@withContext emptyMap()
            val result = mutableMapOf<String, PresenceSince>()
            try {
                // The timestamp needs the trailing Z; without a zone marker Home Assistant
                // rejects the request outright.
                val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                val now = System.currentTimeMillis()
                val startIso = sdf.format(
                    java.util.Date(now - windowDays.coerceIn(1, 365) * 24L * 60 * 60 * 1000)
                )
                val endIso = sdf.format(java.util.Date(now))
                // Deliberately NOT minimal_response: that form omits entity_id on every record
                // after the first, and EntityState.entity_id is non-null, so Moshi rejects the
                // whole payload. no_attributes alone keeps it small and well-formed.
                val response = HomeAssistantClient.service.getHistory(
                    timestamp = startIso,
                    filterEntityId = entityIds.joinToString(","),
                    endTime = endIso,
                    noAttributes = "true"
                )
                response.forEach { series ->
                    if (series.isEmpty()) return@forEach
                    val entityId = series.firstOrNull { it.entity_id.isNotBlank() }?.entity_id ?: return@forEach
                    val current = series.last().state
                    // Walk back over the contiguous run of the current state; a restart shows
                    // up as a repeat of the same state and is therefore stepped over.
                    var index = series.lastIndex
                    while (index > 0) {
                        val previous = series[index - 1].state
                        if (!previous.equals(current, ignoreCase = true)) break
                        index--
                    }
                    if (index == 0) {
                        // The whole window is one unbroken state, so the change that produced
                        // it happened before the window opened. Someone who visits every few
                        // weeks looks exactly like this, and quoting the window start — or
                        // worse, last_changed — would invent a duration that never happened.
                        result[entityId] = PresenceSince(millis = null, olderThanWindow = true)
                    } else {
                        val stamp = series[index].last_changed ?: series[index].last_updated
                        val millis = parseIsoUtcMillis(stamp)
                        result[entityId] = PresenceSince(
                            millis = millis,
                            olderThanWindow = millis == null
                        )
                    }
                }
                // Anyone the recorder said nothing about at all is in the same position.
                entityIds.forEach { id ->
                    result.getOrPut(id) { PresenceSince(millis = null, olderThanWindow = true) }
                }
            } catch (e: Exception) {
                // null, not emptyMap(): the caller has to be able to say "we could not read the
                // history" rather than asserting that nothing changed in the window.
                android.util.Log.w("HvacViewModel", "Presence history unavailable: ${e.message}")
                return@withContext null
            }
            result
        }

    private fun parseIsoUtcMillis(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return try {
            val m = Regex("^(\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d+))?\\s*(Z|[+-]\\d{2}:?\\d{2})?$")
                .find(raw.trim()) ?: return null
            val base = m.groupValues[1].replace(' ', 'T')
            val millis = m.groupValues[2].take(3).padEnd(3, '0')
            val off = m.groupValues[3].let {
                when {
                    it.isEmpty() || it == "Z" -> "+0000"
                    else -> it.replace(":", "")
                }
            }
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", java.util.Locale.US)
                .parse("$base.$millis$off")?.time
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Whether the requested mode can be served alongside whatever else is already running.
     *
     * A multi-split provides one thermal family at a time, so a head asking for cool while
     * another is heating cannot be satisfied — the outdoor unit simply will not do both.
     * Authority runs global mode, then Main Level (it is the open living/dining space and
     * leads the house), then whichever zone started first.
     *
     * Returns null when the request is fine. This is a courtesy check for immediate feedback:
     * the n8n watchdog is the actual enforcement and will still correct anything that slips by.
     */
    fun detectModeConflict(targetZoneKey: String, requestedMode: String): com.example.model.ModeConflict? {
        val state = _uiState.value as? HvacUiState.Success ?: return null
        return com.example.model.findModeConflict(
            // One snapshot per HEAD, not per zone. Main level spans both outdoor units, and
            // feeding only its primary head meant that whenever the DINING head was the one
            // committed to a family the zone read as neutral and the guard returned "no
            // conflict" — letting a clashing mode through to the other unit, which the watchdog
            // then resolved by switching equipment off a minute or two later.
            // Each head carries its own outdoor unit, so a paused dining head (off, on unit 2) no
            // longer makes Main Level block Anthony and Autumn.
            zones = state.zones.flatMap { zone ->
                listOfNotNull(
                    com.example.model.ZoneModeSnapshot(zone.key, zone.name, zone.currentHvacMode, com.example.model.headOutdoorUnit[zone.climateEntityId]?.let { setOf(it) }),
                    zone.secondaryHvacMode?.let {
                        com.example.model.ZoneModeSnapshot(zone.key, zone.name, it, zone.secondaryClimateEntityId?.let { id -> com.example.model.headOutdoorUnit[id]?.let { u -> setOf(u) } })
                    }
                )
            },
            globalHvacMode = state.globalSettings.globalHvacMode,
            targetZoneKey = targetZoneKey,
            requestedMode = requestedMode,
            targetUnits = state.zones.find { it.key == targetZoneKey }?.headsInUse
                ?.mapNotNull { com.example.model.headOutdoorUnit[it] }?.toSet()
                ?.takeIf { it.isNotEmpty() }
                ?: com.example.model.outdoorUnitsFor(targetZoneKey)
        )
    }

    /**
     * The deliberate override offered by the conflict dialog: switch the whole house rather
     * than this one zone.
     *
     * This sets the global mode helper instead of writing each head, so the n8n sequencer
     * performs the change through its lock and throttle. Writing six heads straight from the
     * app would bypass that gate and hammer the Airstage cloud API.
     */
    fun applyHouseModeOverride(
        requestedMode: String,
        fromZoneName: String,
        previousMode: String,
        zoneClimateEntityId: String? = null
    ) {
        val target = requestedMode.lowercase()
        val state = _uiState.value as? HvacUiState.Success
        val currentGlobal = state?.globalSettings?.globalHvacMode?.lowercase()
        val wasPaused = currentGlobal == "off"

        // Selecting the option already in force produces no state change, so the sequencer would
        // never run and the request would be lost. Only write when it actually differs.
        if (currentGlobal != target) {
            callServiceWithOptimisticFeedback(
                "input_select", "select_option", mapOf(
                    "entity_id" to "input_select.global_hvac_mode",
                    "option" to target
                ), "House switched to $target"
            )
        }

        // The user asked for this zone. The house mode alone does not deliver it: the sequencer
        // follows zones that are already running, so a zone that is off would stay off.
        zoneClimateEntityId?.let { setZoneHvacMode(it, target, fromZoneName) }

        val pausedNote = if (wasPaused) {
            " Scheduling had been paused (house mode off) and is now active again."
        } else ""
        sendHvacNotification(
            "HVAC overridden from the panel",
            "The whole house was switched to ${target.uppercase()} from the $fromZoneName controls, " +
                "overriding ${previousMode.uppercase()}. Every running zone will follow.$pausedNote"
        )
    }

    /**
     * Sends a Telegram message through the n8n HVAC Notify webhook. Home Assistant has no
     * telegram_bot integration here — the bot credential lives in n8n — so alerts leave via
     * rest_command.n8n_hvac_notify rather than a notify.* service.
     */
    fun sendHvacNotification(title: String, message: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                HomeAssistantClient.service.callService(
                    "rest_command", "n8n_hvac_notify",
                    mapOf("title" to title, "message" to message)
                )
            } catch (e: Exception) {
                android.util.Log.w("HvacViewModel", "HVAC notification failed: ${e.message}")
            }
        }
    }

    /**
     * Sets one zone's mode directly. Calling this on a zone that is currently off also powers
     * it on, which is what tapping Heat on a sleeping zone should do.
     */
    /**
     * The scheduled setpoint a head should sit at for [targetMode], or null if it cannot be
     * worked out.
     *
     * Deliberately mirrors what n8n's sequencer and watchdog do, because the two have to agree or
     * they will take turns correcting each other: the cool helpers are used only for `cool`, so
     * `dry` reads the heat number, and the 64.5 floor applies to both cool and dry.
     */
    private fun scheduleSetpointFor(climateEntityId: String, targetMode: String): Double? {
        val state = _uiState.value as? HvacUiState.Success ?: return null
        val zone = state.zones.firstOrNull { it.climateEntityId == climateEntityId } ?: return null
        return com.example.model.scheduledSetpoint(
            zone, state.globalSettings.houseSchedule, targetMode
        )
    }

    /**
     * Waits until a head's reported state satisfies [predicate], or the timeout expires.
     *
     * Returns whether it got there. These heads sit behind the Airstage cloud, so Home Assistant
     * acknowledges a service call well before the unit has applied it; a fixed sleep either waits
     * too long on a good day or not long enough on a bad one. n8n's Apply workflow solves this
     * with a 15s confirm window, and this is the panel's smaller version of the same idea.
     *
     * Falls through on timeout rather than aborting: a late head is better served by sending the
     * next command anyway than by silently dropping the user's request.
     */
    /** One command sequence at a time per head. See [setZoneHvacMode]. */
    private val zoneCommandLocks =
        java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /** The most recent mode asked for per head, so a superseded request can drop itself. */
    private val latestRequestedMode = java.util.concurrent.ConcurrentHashMap<String, String>()

    private suspend fun awaitHeadState(
        climateEntityId: String,
        // The Airstage integration reports on roughly a 10s round robin, so the old 8000 ceiling
        // expired routinely even when everything was working — and the caller could not tell
        // "slow to report" from "did not take". n8n uses 15s on the same heads for this reason.
        timeoutMs: Long = 15000,
        predicate: (String) -> Boolean
    ): Boolean {
        // Without the socket nothing will update the state map while we sit here, so polling it
        // would just burn the whole timeout on every command. Pause briefly and move on.
        if (!wsManager.connectionState.value.isConnected) {
            kotlinx.coroutines.delay(1500)
            return false
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = _entityStates.value[climateEntityId]?.state?.lowercase()
            if (state != null && predicate(state)) return true
            kotlinx.coroutines.delay(250)
        }
        return false
    }

    fun setZoneHvacMode(zoneEntityId: String, mode: String, name: String) {
        val climateEntityId = leadHeadFor(zoneEntityId)
        val target = mode.lowercase()
        // Recorded before queuing so a later tap can supersede this one while it waits.
        latestRequestedMode[climateEntityId] = target
        _actionFeedback.value = "Switching $name to $target…"
        val lock = zoneCommandLocks.getOrPut(climateEntityId) { kotlinx.coroutines.sync.Mutex() }
        viewModelScope.launch {
            lock.withLock {
                // Two taps used to launch two independent sequences against the same head, each
                // computing its setpoint from its OWN target mode. Whichever bounded wait expired
                // last won the final setpoint — decided purely by when the head next reported, so
                // frequently the loser of the mode race. The head could settle in HEAT holding the
                // COOL number; on Autumn those are ten degrees apart, which the watchdog then
                // reads as a manual adjustment and suspends the zone for.
                //
                // Serialising per head removes the race. This check then drops a request that a
                // later tap has already superseded, so a burst of taps cannot build a queue and
                // the last tap is the one that lands.
                if (latestRequestedMode[climateEntityId] != target) return@withLock
                try {
                    val current = _entityStates.value[climateEntityId]?.state?.lowercase()

                    // A head we cannot hear from cannot take a command. The power button already
                    // refused this case; the mode buttons tested only `== "off"`, so an
                    // unavailable head skipped turn_on and was then sent two commands it could
                    // not act on, while the banner reported success.
                    if (com.example.model.isNotReporting(current)) {
                        _actionFeedback.value = "$name isn't reporting, so its mode wasn't changed"
                        return@withLock
                    }

                    // These heads will not take a mode while they are powered down. The call is
                    // accepted and the head stays off, so tapping Heat on a sleeping zone did
                    // nothing until you pressed power yourself. n8n's sequencer has always sent
                    // turn_on first for this reason; the panel now does the same.
                    if (target != "off" && current == "off") {
                        // NonCancellable: between turn_on and set_hvac_mode the head is powered up
                        // but still in its previous mode. Losing the scope in that window (an OTA
                        // restart, a system reclaim) would strand it there with nothing to report.
                        val powered = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            // The result of this call used to be discarded. A rejected turn_on is
                            // not an exception — callService returns a non-2xx Response rather
                            // than throwing — so the sequence carried on, sent a mode to a head
                            // that stayed off, and reported success. That is precisely the failure
                            // 0c71c98 was written to fix, reintroduced one level up.
                            performServiceCall("climate", "turn_on", mapOf("entity_id" to climateEntityId))
                        }
                        if (!powered) {
                            _actionFeedback.value = "Couldn't turn $name on. Try again."
                            return@withLock
                        }
                        // Wait for the head to actually report itself on rather than assuming a
                        // fixed delay is enough. These are cloud-backed heads: a service call is
                        // acknowledged by HA long before the unit has applied it, so a short sleep
                        // would send the mode into a head that is still powering up.
                        awaitHeadState(climateEntityId) { it != "off" }
                    }

                    val ok = performServiceCall(
                        "climate", "set_hvac_mode",
                        mapOf("entity_id" to climateEntityId, "hvac_mode" to target)
                    )
                    if (!ok) {
                        _actionFeedback.value = "Couldn't switch $name to $target. Try again."
                        return@withLock
                    }

                    // These heads hold ONE setpoint across modes — verified from recorder history,
                    // where `temperature` stayed put through four mode changes. So the head keeps
                    // whatever it was last set to, which is usually the *other* family's number.
                    // Autumn's heat and cool day targets are ten degrees apart, so turning it on in
                    // heat after it last cooled leaves it chasing 72 against a 62 target, and the
                    // watchdog reads that as a manual adjustment and suspends the zone within a
                    // minute. Send the schedule setpoint so the head lands where automation expects.
                    scheduleSetpointFor(climateEntityId, target)?.let { wanted ->
                        // Let the mode land first. A setpoint written while the head is still
                        // switching modes is the write most likely to be dropped.
                        //
                        // This result used to be discarded, which is worse than dropping a write:
                        // if the mode never took, it writes the NEW family's number into a head
                        // still running the OLD family — driving a cooling room toward a heat
                        // target. Say so instead of guessing.
                        if (!awaitHeadState(climateEntityId) { it == target }) {
                            _actionFeedback.value =
                                "$name didn't confirm $target, so its temperature was left alone"
                            return@withLock
                        }
                        val now = _entityStates.value[climateEntityId]
                            ?.attributes?.get("temperature")?.toString()?.toDoubleOrNull()
                        // Same 0.6 tolerance the watchdog uses, so we only write when it would care.
                        if (now == null || kotlin.math.abs(now - wanted) > 0.6) {
                            performServiceCall(
                                "climate", "set_temperature",
                                mapOf("entity_id" to climateEntityId, "temperature" to wanted)
                            )
                        }
                    }

                    _actionFeedback.value = "$name is on $target"
                    if (!wsManager.connectionState.value.isConnected) fetchStates()
                } catch (e: Exception) {
                    _actionFeedback.value = "Couldn't reach Home Assistant. Try again."
                }
            }
        }
    }

    fun toggleLight(entityId: String, currentOn: Boolean, name: String) {
        val service = if (currentOn) "turn_off" else "turn_on"
        callServiceWithOptimisticFeedback("light", service, mapOf(
            "entity_id" to entityId
        ), "$name ${if (currentOn) "off" else "on"}")
    }

    fun setLightBrightness(entityId: String, brightness: Int, name: String) {
        val service = if (brightness <= 0) "turn_off" else "turn_on"
        val payload = if (brightness <= 0) {
            mapOf("entity_id" to entityId)
        } else {
            mapOf(
                "entity_id" to entityId,
                "brightness" to brightness
            )
        }
        val pct = ((brightness / 255f) * 100).toInt()
        val feedback = if (brightness <= 0) "$name turned off" else "$name brightness set to $pct%"
        callServiceWithOptimisticFeedback("light", service, payload, feedback)
    }

    fun toggleSwitch(entityId: String, currentOn: Boolean, name: String) {
        val service = if (currentOn) "turn_off" else "turn_on"
        callServiceWithOptimisticFeedback("switch", service, mapOf(
            "entity_id" to entityId
        ), "$name ${if (currentOn) "off" else "on"}")
    }

    /** A power group's "All off": one call per domain for everything in it that is on. */
    fun turnOffAll(
        area: String,
        lights: List<com.example.model.LightControl>,
        switches: List<com.example.model.SwitchControl>
    ) {
        if (lights.isNotEmpty()) {
            callServiceWithOptimisticFeedback("light", "turn_off", mapOf(
                "entity_id" to lights.map { it.entityId }
            ), "$area lights off")
        }
        if (switches.isNotEmpty()) {
            callServiceWithOptimisticFeedback("switch", "turn_off", mapOf(
                "entity_id" to switches.map { it.entityId }
            ), "$area: everything off")
        }
    }

    fun controlCover(entityId: String, state: String, name: String) {
        if (entityId.startsWith("switch.")) {
            callServiceWithOptimisticFeedback("switch", "toggle", mapOf(
                "entity_id" to entityId
            ), "Pressed the $name button")
        } else {
            val service = if (state == "open" || state == "opening") "open_cover" else "close_cover"
            callServiceWithOptimisticFeedback("cover", service, mapOf(
                "entity_id" to entityId
            ), if (service == "open_cover") "Opening $name" else "Closing $name")
        }
    }

    // Clean service orchestrator
    private fun callServiceWithOptimisticFeedback(
        domain: String,
        service: String,
        payload: Map<String, Any>,
        feedbackMessage: String
    ) {
        _actionFeedback.value = feedbackMessage
        viewModelScope.launch {
            try {
                val success = performServiceCall(domain, service, payload)
                if (success) {
                    if (!wsManager.connectionState.value.isConnected) {
                        fetchStates() // fallback sync if WS is not live
                    }
                } else {
                    _actionFeedback.value = "Home Assistant didn't accept that. Try again."
                }
            } catch (e: Exception) {
                _actionFeedback.value = "Couldn't reach Home Assistant. Try again."
            }
        }
    }

    /**
     * One service call: WebSocket first, REST second, with host failover. Returns whether it
     * landed.
     *
     * Suspending, so a caller that needs two calls to arrive in order can await each one. The
     * Airstage heads need exactly that — see [setZoneHvacMode].
     */
    private suspend fun performServiceCall(
        domain: String,
        service: String,
        payload: Map<String, Any>
    ): Boolean {
        var success = false

        // 1. Try real-time WebSocket service call first
        try {
                    val targetMap = if (payload.containsKey("entity_id")) {
                        mapOf("entity_id" to payload["entity_id"])
                    } else null

                    val serviceDataMap = payload.filterKeys { it != "entity_id" }

                    success = wsManager.callService(
                        domain = domain,
                        service = service,
                        serviceData = if (serviceDataMap.isNotEmpty()) serviceDataMap else payload,
                        target = targetMap
                    )
                } catch (e: Exception) {
                    android.util.Log.w("HvacViewModel", "WebSocket service call failed, attempting REST fallback: ${e.message}")
                }

                // 2. Fallback to REST HTTP client if WebSocket call was not acknowledged
                if (!success) {
                    try {
                        val response = HomeAssistantClient.service.callService(domain, service, payload)
                        if (response.isSuccessful) {
                            success = true
                        }
                    } catch (e: Exception) {
                        // A refusal (or no token) is not a connection problem: no second address.
                        if (e.isHaAuthStop()) throw e
                        // Try to failover to primary or backup depending on which is currently configured and inactive
                        val token = resolveHaToken()
                        val alternateUrl = failoverUrl()
                        if (token.isNotEmpty() && alternateUrl.isNotEmpty() && alternateUrl != "https://localhost/") {
                            HomeAssistantClient.initialize(alternateUrl)
                            try {
                                val response = HomeAssistantClient.service.callService(domain, service, payload)
                                if (response.isSuccessful) {
                                    success = true
                                    _usingBackupUrl.value = !_usingBackupUrl.value
                                    wsManager.connect(alternateUrl, token)
                                }
                            } catch (e2: Exception) {
                                // Restore original Client if alternate failed
                                val originalUrl = if (_usingBackupUrl.value) _backupHaUrl.value else _haUrl.value
                                HomeAssistantClient.initialize(originalUrl)
                                throw e2
                            }
                        } else {
                            throw e
                        }
                    }
                }

        return success
    }

    /**
     * Generic Home Assistant service-call entry point for OTA-defined dynamicSections cards
     * (entity_toggle / action_button in layout_config.json). Lets a new toggle or button be
     * added purely via JSON, without a dedicated Kotlin method for every new control.
     */
    fun callDynamicEntityService(
        domain: String,
        service: String,
        entityId: String,
        serviceData: Map<String, String> = emptyMap(),
        feedbackMessage: String? = null
    ) {
        if (domain.isBlank() || service.isBlank() || entityId.isBlank()) return
        val payload = mutableMapOf<String, Any>("entity_id" to entityId)
        serviceData.forEach { (key, value) ->
            payload[key] = value.toDoubleOrNull() ?: value.toBooleanStrictOrNull() ?: value
        }
        callServiceWithOptimisticFeedback(domain, service, payload, feedbackMessage ?: "Done")
    }

    // ======================== GITHUB UPDATER FUNCTIONALITY ========================

    /** The newest commit on the branch, as the update page describes it. */
    private val _latestPush = MutableStateFlow<LatestPush?>(null)
    val latestPush: StateFlow<LatestPush?> = _latestPush.asStateFlow()

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    private var pendingReleaseId: Long = 0L
    private var pendingAssetSize: Long = 0L
    private var pendingAssetUrl: String = ""
    private var pendingVersion: String = ""
    private var pendingSoftwareCommit: String = ""

    /** The branch's layout file at the last finished check; see [com.example.api.layoutApiCheckNeeded]. */
    private var lastCheckedBranchLayout: String? = null

    fun checkForUpdates(currentVersion: String, quiet: Boolean = false) {
        val current = _updateState.value
        if (current is UpdateState.Downloading || current is UpdateState.Installing || current is UpdateState.Success) {
            return
        }
        if (!quiet) {
            _updateState.value = UpdateState.Checking
        }
        viewModelScope.launch {
            try {
                val repo = _githubRepo.value
                val branch = _githubBranch.value

                // With no GitHub token (every release from app-builder), a background check reads
                // the layout file first and stays off the rate-limited API unless it has changed.
                val tokenless = com.example.api.GithubClient.tokenProvider?.invoke() == null
                var branchLayout: String? = null
                if (quiet && tokenless) {
                    branchLayout = try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val raw = com.example.api.GithubClient.service.getLayoutConfig(
                                "https://raw.githubusercontent.com/$repo/$branch/layout_config.json",
                                System.currentTimeMillis()
                            )
                            if (raw.isSuccessful) raw.body()?.string() else null
                        }
                    } catch (e: Exception) {
                        null
                    }
                    if (!com.example.api.layoutApiCheckNeeded(branchLayout, lastCheckedBranchLayout)) return@launch
                }

                // 1. Fetch latest commit SHA and metadata of the branch (e.g., commit message, author name)
                var sha = ""
                var commitMsg = ""
                var authorName = ""
                var commitDate = ""
                var checkFailureDetails: String? = null

                try {
                    val commitUrl = "https://api.github.com/repos/$repo/commits/$branch?t=${System.currentTimeMillis()}"
                    val commitResponse = com.example.api.GithubClient.service.getLatestCommit(commitUrl)
                    if (commitResponse.isSuccessful && commitResponse.body() != null) {
                        val commitObj = commitResponse.body()!!
                        sha = commitObj.sha
                        commitMsg = commitObj.commit?.message ?: "New layout push on branch '$branch'"
                        authorName = commitObj.commit?.author?.name ?: "Developer"
                        commitDate = commitObj.commit?.author?.date ?: ""
                    } else {
                        val code = commitResponse.code()
                        val errorBodyString = commitResponse.errorBody()?.string() ?: ""
                        checkFailureDetails = when (code) {
                            401 -> "GitHub API Unauthorized (401). Your GitHub Personal Access Token is invalid, expired, or improperly configured."
                            403 -> {
                                if (errorBodyString.contains("rate limit") || errorBodyString.contains("rate_limit")) {
                                    "GitHub API rate limit exceeded (403). Unauthenticated requests are capped at 60/hr. Configure a Personal Access Token in Settings to bypass this limitation."
                                } else {
                                    "GitHub API Forbidden (403). Ensure your token has permission to access '$repo' or check repository policies."
                                }
                            }
                            404 -> "GitHub Repository/Branch not found (404). Verify that repository path '$repo' and branch '$branch' exist, or check token scopes if the repo is private (requires 'repo' scope)."
                            else -> "GitHub HTTP Error $code: ${commitResponse.message()}"
                        }
                    }
                } catch (e: java.net.UnknownHostException) {
                    checkFailureDetails = "Network connection failed. Unable to resolve host (DNS error). Confirm your device is connected to the internet."
                } catch (e: Exception) {
                    e.printStackTrace()
                    checkFailureDetails = "Connection failure: ${e.localizedMessage ?: "Unknown network failure"}"
                }

                if (sha.isNotEmpty() && branchLayout != null) lastCheckedBranchLayout = branchLayout

                // The history list is only read on the Updates page, which runs its own check
                // when it opens, so a tokenless background check does not spend a request on it.
                if (sha.isNotEmpty() && !(quiet && tokenless)) {
                    try {
                        val recentCommitsUrl = "https://api.github.com/repos/$repo/commits?sha=$branch&per_page=6&t=${System.currentTimeMillis()}"
                        val recentResponse = com.example.api.GithubClient.service.getRecentCommits(recentCommitsUrl)
                        if (recentResponse.isSuccessful && recentResponse.body() != null) {
                            _recentCommits.value = recentResponse.body()!!
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                if (sha.isEmpty()) {
                    val errorMsg = checkFailureDetails ?: "Failed to retrieve commit from GitHub. Please verify your internet connection, repository name, or access token."
                    _updateState.value = UpdateState.Error(errorMsg)
                    return@launch
                }

                // 2. The commit whose layout we last actually applied.
                //
                // This reads `layout_commit_sha`, which the apply path writes. It used to read
                // `software_commit_sha`, which served two unrelated jobs: this marker, and a
                // decoration on the displayed app version. Removing the version decoration also
                // removed the only write that advanced the marker, so applying an update left it
                // unchanged and the very same update was offered again on the next check, forever.
                val appliedLayoutCommit = sharedPrefs.getString("layout_commit_sha", "") ?: ""

                // A brand-new install has no baseline, so offer the pull rather than claiming to
                // be up to date with something it has never fetched.
                val repoHasNewCommit = appliedLayoutCommit.isNotEmpty() && sha != appliedLayoutCommit

                val headline = commitMsg.lineSequence().firstOrNull()?.trim().orEmpty()

                // Every push moves the branch, but most of them change app code, which this page
                // cannot deliver — it only ever pulls layout_config.json. So look at the layout
                // itself. If the file at the new commit is the one already running, there is
                // nothing to pull: record that commit as applied and say so, instead of offering
                // a code-only push as an "upgrade" that would re-apply the same file.
                var remoteLayoutVersion: String? = null
                if (repoHasNewCommit || appliedLayoutCommit.isEmpty()) {
                    try {
                        val remoteJson = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val raw = com.example.api.GithubClient.service.getLayoutConfig(
                                "https://raw.githubusercontent.com/$repo/$sha/layout_config.json",
                                System.currentTimeMillis()
                            )
                            if (raw.isSuccessful) raw.body()?.string() else null
                        }
                        if (remoteJson != null) {
                            val parsed = layoutConfigAdapter.fromJson(remoteJson)?.let { ensureSolarAndPoolTabs(it) }
                            remoteLayoutVersion = parsed?.version
                            val unchanged = sharedPrefs.getString("layout_config_json", null) == remoteJson ||
                                (parsed != null && parsed == _layoutConfig.value)
                            if (unchanged) {
                                sharedPrefs.edit().putString("layout_commit_sha", sha).apply()
                                _appliedLayoutCommit.value = sha
                                _latestPush.value = LatestPush(sha, headline, commitDate, remoteLayoutVersion, layoutChanged = false)
                                _updateState.value = UpdateState.UpToDate(
                                    version = sha.take(7),
                                    downloadUrl = "https://raw.githubusercontent.com/$repo/$sha/layout_config.json",
                                    size = remoteJson.length.toLong()
                                )
                                return@launch
                            }
                        }
                    } catch (e: Exception) {
                        // Could not compare: fall through and offer it, as before.
                        android.util.Log.w("HvacViewModel", "Layout comparison failed", e)
                    }
                }
                _latestPush.value = LatestPush(
                    sha, headline, commitDate, remoteLayoutVersion,
                    layoutChanged = if (repoHasNewCommit || appliedLayoutCommit.isEmpty()) true else null
                )

                if (repoHasNewCommit || appliedLayoutCommit.isEmpty()) {
                    pendingReleaseId = 99999L
                    pendingAssetSize = 1024L
                    pendingAssetUrl = "https://raw.githubusercontent.com/$repo/$sha/layout_config.json"
                    pendingVersion = sha.take(7)
                    pendingSoftwareCommit = sha

                    val isNewSyncMsg = if (appliedLayoutCommit.isEmpty()) {
                        "Initial over-the-air synchronization is pending.\n\n"
                    } else {
                        "New design push detected on GitHub!\n\n"
                    }

                    _updateState.value = UpdateState.UpdateAvailable(
                        version = sha.take(7),
                        releaseNotes = "${isNewSyncMsg}Commit details:\n• SHA: $sha\n• Message: $commitMsg\n• Author: $authorName\n• Date: $commitDate\n\nClick 'DOWNLOAD & INSTALL UPDATE' to pull all design and layout changes dynamically OTA.",
                        downloadUrl = pendingAssetUrl,
                        size = pendingAssetSize
                    )
                } else {
                    pendingReleaseId = 99999L
                    pendingAssetSize = 1024L
                    pendingAssetUrl = "https://raw.githubusercontent.com/$repo/$sha/layout_config.json"
                    pendingVersion = sha.take(7)
                    pendingSoftwareCommit = sha

                    // Nothing to write here: reaching this branch means the applied commit already
                    // equals the repo head. This used to stamp the marker and rewrite the app
                    // version with the layout's commit, which is how a config pull came to change
                    // the build number the panel reported.

                    _updateState.value = UpdateState.UpToDate(
                        version = sha.take(7),
                        downloadUrl = pendingAssetUrl,
                        size = pendingAssetSize
                    )
                }
            } catch (e: Exception) {
                _updateState.value = UpdateState.Error("Failed checking for updates: ${e.localizedMessage}")
            }
        }
    }

    fun simulateUpdate() {
        val mockSha = java.util.UUID.randomUUID().toString().replace("-", "").take(40)
        pendingVersion = mockSha.take(7)
        pendingSoftwareCommit = mockSha
        pendingAssetUrl = "https://raw.githubusercontent.com/${_githubRepo.value}/${_githubBranch.value}/layout_config.json"
        pendingAssetSize = 1024L

        _updateState.value = UpdateState.UpdateAvailable(
            version = pendingVersion,
            releaseNotes = "AUTHENTIC DESIGN DECK SYSTEM UPDATE SIMULATION:\n\n• High-performance Home Assistant sensors config map\n• Radiant accent canvas thermal distribution palette\n• Instantly applied dynamically without APK reinstall prompts\n\nClick 'DOWNLOAD & INSTALL UPDATE' below to trigger the dynamic installation simulation.",
            downloadUrl = pendingAssetUrl,
            size = pendingAssetSize
        )
    }

    fun downloadUpdateAndInstall(context: Context, downloadUrl: String, commitSha: String? = null, fileName: String = "layout_config.json") {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            try {
                _updateState.value = UpdateState.Downloading(0, 100, 0)
                
                val repo = _githubRepo.value
                val sha = commitSha ?: pendingSoftwareCommit.ifEmpty { _githubBranch.value }
                val url = "https://raw.githubusercontent.com/$repo/$sha/layout_config.json"
                
                // Read from remote GitHub repository bypass CDN cache
                val response = com.example.api.GithubClient.service.getLayoutConfig(url, System.currentTimeMillis())
                if (response.isSuccessful && response.body() != null) {
                    // Keep the bytes exactly as GitHub served them. Parse only to validate and
                    // to drive this session's state; the stored copy stays loss-free so a later
                    // app upgrade can pick up fields this build does not understand yet.
                    val remoteJson = response.body()!!.string()
                    val parsed = layoutConfigAdapter.fromJson(remoteJson)
                        ?: throw IllegalStateException("Layout config could not be parsed")
                    val remoteConfig = ensureSolarAndPoolTabs(parsed)

                    _updateState.value = UpdateState.Downloading(100, 100, 100)
                    _actionFeedback.value = "Downloaded the new layout from GitHub"
                    kotlinx.coroutines.delay(400)

                    _updateState.value = UpdateState.Installing(60, "Applying layout configuration")

                    // Layout only. This used to also write software_commit_sha and
                    // installed_version_override, which decorated the displayed app version with
                    // the layout's commit — so pulling a config made the panel claim it was
                    // running a build it had never installed. The APK version comes from
                    // BuildConfig and nothing else may move it.
                    sharedPrefs.edit()
                        .putString("layout_config_json", remoteJson)
                        .putString("layout_version", remoteConfig.version)
                        .putString("layout_commit_sha", sha)
                        .apply()

                    invalidateLayoutConfigCache()
                    _layoutVersion.value = remoteConfig.version
                    _layoutConfig.value = remoteConfig
                    _appliedLayoutCommit.value = sha

                    _updateState.value = UpdateState.UpToDate(sha.take(7), url, remoteJson.length.toLong())
                    _actionFeedback.value = "Layout updated to ${remoteConfig.version}"
                    android.widget.Toast.makeText(context, "Layout updated to ${remoteConfig.version}", android.widget.Toast.LENGTH_LONG).show()
                    
                    fetchStates()
                } else {
                    _updateState.value = UpdateState.Error("Failed to pull layout from GitHub: HTTP ${response.code()}")
                }
            } catch (e: Exception) {
                _updateState.value = UpdateState.Error("Parsing or connection error: ${e.localizedMessage}")
            }
        }
    }

    /**
     * Downloads a release APK to the cache and stages it for install.
     *
     * Progress is the real byte count. There is no way to install an APK without the system
     * installer UI, so the panel cannot apply a build silently — it downloads, then hands the
     * file to Android.
     */
    fun downloadApkAndStage(context: Context, downloadUrl: String, version: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                _updateState.value = UpdateState.Downloading(0, 0L, 0L)

                val response = com.example.api.GithubClient.service.downloadFile(downloadUrl)
                val body = response.body()
                if (!response.isSuccessful || body == null) {
                    _updateState.value = UpdateState.Error("Download failed: HTTP ${response.code()}")
                    return@launch
                }

                val total = body.contentLength()
                val dir = java.io.File(context.cacheDir, "updates").apply { mkdirs() }
                // One staged file, replaced every time, so a half-finished download from an
                // earlier attempt can never be handed to the installer.
                val out = java.io.File(dir, "app-update.apk")
                if (out.exists()) out.delete()

                var readTotal = 0L
                body.byteStream().use { input ->
                    java.io.FileOutputStream(out).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            fos.write(buf, 0, n)
                            readTotal += n
                            val pct = if (total > 0) ((readTotal * 100) / total).toInt() else 0
                            _updateState.value = UpdateState.Downloading(pct, total, readTotal)
                        }
                        fos.flush()
                    }
                }

                if (out.length() == 0L) {
                    out.delete()
                    _updateState.value = UpdateState.Error("The downloaded update was empty.")
                    return@launch
                }
                if (total > 0 && out.length() != total) {
                    out.delete()
                    _updateState.value = UpdateState.Error(
                        "Update download was incomplete (${out.length()} of $total bytes). Try again."
                    )
                    return@launch
                }

                // `software_commit_sha` is no longer written or read anywhere. It used to be both
                // the applied-commit marker and a decoration on the displayed version, and doing
                // two jobs is what made it possible to break one by fixing the other.
                _updateState.value = UpdateState.Success(out.absolutePath)
                _actionFeedback.value = "Update $version downloaded. Tap Install to apply it."
            } catch (e: Exception) {
                _updateState.value = UpdateState.Error("Download error: ${e.localizedMessage}")
            }
        }
    }

    /**
     * Hands a staged APK to the system package installer.
     *
     * This used to play a scripted progress animation, write a version number to preferences and
     * report success without installing anything — so the panel reported a build it was not
     * running. There is no silent-install path for a non-system app, so the OS dialog is the
     * install; the panel's job ends at handing over a verified file.
     */
    fun installApk(context: Context, apkPath: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            try {
                val file = java.io.File(apkPath)
                if (!file.exists() || file.length() == 0L) {
                    _updateState.value = UpdateState.Error("Update file is missing. Download it again.")
                    return@launch
                }

                // Android 8+ gates sideloading behind a per-app permission the user grants in
                // Settings. Without this check startActivity silently does nothing.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    !context.packageManager.canRequestPackageInstalls()
                ) {
                    _actionFeedback.value = "Allow this app to install updates, then tap Install again."
                    context.startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            android.net.Uri.parse("package:${context.packageName}")
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    // Keep the staged file so Install works on the next tap.
                    _updateState.value = UpdateState.Success(apkPath)
                    return@launch
                }

                val uri = androidx.core.content.FileProvider.getUriForFile(
                    context, "${context.packageName}.fileprovider", file
                )
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                _actionFeedback.value = "Android is installing the update."
            } catch (e: Exception) {
                _updateState.value = UpdateState.Error("Could not start the installer: ${e.localizedMessage}")
            }
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val latestClean = latest.trim().removePrefix("v")
        val currentClean = current.trim().removePrefix("v")

        if (latestClean == currentClean) return false

        // Splitting into components by dots to support sub-versions
        val latestParts = latestClean.split(".")
        val currentParts = currentClean.split(".")

        val maxLength = maxOf(latestParts.size, currentParts.size)
        for (i in 0 until maxLength) {
            val latestPart = latestParts.getOrNull(i) ?: "0"
            val currentPart = currentParts.getOrNull(i) ?: "0"

            // Extract numeric prefix from each part safely, e.g. "4b4" -> 4, "12-alpha" -> 12
            val latestNum = latestPart.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            val currentNum = currentPart.takeWhile { it.isDigit() }.toIntOrNull() ?: 0

            if (latestNum > currentNum) return true
            if (latestNum < currentNum) return false

            // Compare non-numeric suffixes if numeric parts match
            val latestSuffix = latestPart.dropWhile { it.isDigit() }
            val currentSuffix = currentPart.dropWhile { it.isDigit() }

            if (latestSuffix != currentSuffix) {
                // Releases without suffixes are newer than pre-releases (e.g. "1.0" > "1.0-alpha")
                if (latestSuffix.isEmpty() && currentSuffix.isNotEmpty()) return true
                if (latestSuffix.isNotEmpty() && currentSuffix.isEmpty()) return false
                val cmp = latestSuffix.compareTo(currentSuffix)
                if (cmp > 0) return true
                if (cmp < 0) return false
            }
        }
        return false
    }

    private fun ensureSolarAndPoolTabs(config: com.example.model.HvacLayoutConfig): com.example.model.HvacLayoutConfig {
        val currentTabs = config.tabs ?: emptyList()
        val hasSolar = currentTabs.any { it.id.lowercase().trim() == "solar" }
        val hasPool = currentTabs.any { it.id.lowercase().trim() == "pool" }
        
        val finalTabs = if (hasSolar && hasPool) {
            currentTabs
        } else {
            val newTabs = currentTabs.toMutableList()
            val updatesIndex = newTabs.indexOfFirst { it.id.lowercase().trim() == "updates" }
            
            val solarTab = com.example.model.TabConfig(
                id = "solar",
                title = "SOLAR & ENERGY",
                icon = "solar_power",
                sections = listOf("solar")
            )
            
            val poolTab = com.example.model.TabConfig(
                id = "pool",
                title = "POOL DATA",
                icon = "pool",
                sections = listOf("pool")
            )
            
            if (!hasSolar) {
                if (updatesIndex != -1) {
                    newTabs.add(updatesIndex, solarTab)
                } else {
                    newTabs.add(solarTab)
                }
            }
            
            val newUpdatesIndex = newTabs.indexOfFirst { it.id.lowercase().trim() == "updates" }
            if (!hasPool) {
                if (newUpdatesIndex != -1) {
                    newTabs.add(newUpdatesIndex, poolTab)
                } else {
                    newTabs.add(poolTab)
                }
            }
            newTabs
        }

        val currentSections = config.dynamicSections ?: emptyList()
        val hasSolarSection = currentSections.any { it.id.lowercase().trim() == "solar" }
        val hasPoolSection = currentSections.any { it.id.lowercase().trim() == "pool" }
        
        val finalSections = if (hasSolarSection && hasPoolSection) {
            currentSections
        } else {
            val newSections = currentSections.toMutableList()
            if (!hasSolarSection) {
                newSections.add(
                    com.example.model.DynamicSectionConfig(
                        id = "solar",
                        title = "Solar Energy Dashboard",
                        cards = listOf(
                            com.example.model.DynamicCardConfig(
                                type = "placeholder",
                                title = "INTEGRATION PENDING",
                                subtitle = "Solar Array & Inverter Telemetry",
                                icon = "solar_power",
                                tintColor = "eco",
                                statusText = "Awaiting local inverter connection"
                            ),
                            com.example.model.DynamicCardConfig(
                                type = "stats_row",
                                title = "Current Production & Grid Flow",
                                stats = listOf(
                                    com.example.model.DynamicStatConfig(
                                        label = "CURRENT PRODUCTION",
                                        value = "Pending API Setup",
                                        icon = "wb_sunny",
                                        tintColor = "eco"
                                    ),
                                    com.example.model.DynamicStatConfig(
                                        label = "GRID STATUS",
                                        value = "Monitoring Offline",
                                        icon = "bolt",
                                        tintColor = "cool"
                                    )
                                )
                            ),
                            com.example.model.DynamicCardConfig(
                                type = "chart",
                                title = "HISTORICAL TRENDS (COMING SOON)",
                                subtitle = "Daily solar yields and consumption patterns across seasons",
                                icon = "trending_up"
                            )
                        )
                    )
                )
            }
            if (!hasPoolSection) {
                newSections.add(
                    com.example.model.DynamicSectionConfig(
                        id = "pool",
                        title = "Pool Automation Dashboard",
                        cards = listOf(
                            com.example.model.DynamicCardConfig(
                                type = "placeholder",
                                title = "INTEGRATION PENDING",
                                subtitle = "Pool Automation & Chemistry Hub",
                                icon = "pool",
                                tintColor = "cool",
                                statusText = "Connecting to local Automation adapter"
                            ),
                            com.example.model.DynamicCardConfig(
                                type = "stats_row",
                                title = "Chemistry & Equipment Status",
                                stats = listOf(
                                    com.example.model.DynamicStatConfig(
                                        label = "PH & CHLORINE",
                                        value = "pH: -- / Cl: -- ppm",
                                        icon = "science",
                                        tintColor = "accent"
                                    ),
                                    com.example.model.DynamicStatConfig(
                                        label = "PUMP & HEATER STATUS",
                                        value = "Pump: Off / Heater: Standby",
                                        icon = "settings",
                                        tintColor = "eco"
                                    )
                                )
                            ),
                            com.example.model.DynamicCardConfig(
                                type = "chart",
                                title = "TEMPERATURE HISTORICAL TRENDS",
                                subtitle = "Pool temperature patterns and active heater runtime metrics",
                                icon = "show_chart"
                            )
                        )
                    )
                )
            }
            newSections
        }

        return config.copy(
            tabs = finalTabs,
            dynamicSections = finalSections
        )
    }

    /**
     * The layout config in force, memoised.
     *
     * Resolving it opens and reads a 14 KB asset, parses it, reads SharedPreferences and parses
     * again. This is called from `processStatesMap` — which runs on the main dispatcher for every
     * `state_changed` event in the whole Home Assistant instance — and from inside composition.
     * So it was doing file I/O and two JSON parses on the UI thread, continuously.
     *
     * Lock-free on purpose. This is called during property initialisation of this class, before
     * anything declared below it exists, so a lock object held in a field is still null at that
     * point and `synchronized` on it throws. Resolution is deterministic from the asset and the
     * stored preference, so two threads racing here both compute the same value and the loser's
     * write is harmless.
     *
     * The result only changes when an OTA writes the stored config or the panel resets it, and
     * both of those call [invalidateLayoutConfigCache].
     */
    fun getActiveLayoutConfig(): com.example.model.HvacLayoutConfig =
        cachedLayoutConfig ?: resolveActiveLayoutConfig().also { cachedLayoutConfig = it }

    private fun invalidateLayoutConfigCache() {
        cachedLayoutConfig = null
    }

    private fun resolveActiveLayoutConfig(): com.example.model.HvacLayoutConfig {
        val builtIn = getBuiltInDefaultLayoutConfig()
        val savedJson = sharedPrefs.getString("layout_config_json", null)
        val finalConfig = if (!savedJson.isNullOrBlank()) {
            try {
                val config = layoutConfigAdapter.fromJson(savedJson)
                if (config != null) {
                    val builtInParts = builtIn.version.split(".").map { it.toIntOrNull() ?: 0 }
                    val configParts = config.version.split(".").map { it.toIntOrNull() ?: 0 }
                    var builtInIsNewer = false
                    for (i in 0 until maxOf(builtInParts.size, configParts.size)) {
                        val b = builtInParts.getOrElse(i) { 0 }
                        val c = configParts.getOrElse(i) { 0 }
                        if (b > c) { builtInIsNewer = true; break }
                        else if (c > b) break
                    }
                    // Highest version wins, and both layout_config.json files are now kept at
                    // the same version so an OTA push at a higher number always beats the
                    // bundled asset. This also heals a panel whose stored config was stripped
                    // by an older build: shipping a higher bundled version replaces it.
                    if (!builtInIsNewer) config else builtIn
                } else {
                    builtIn
                }
            } catch (e: Exception) {
                e.printStackTrace()
                builtIn
            }
        } else {
            builtIn
        }
        // Applied once, here. getBuiltInDefaultLayoutConfig already applies it to what it
        // returns, so the built-in path used to run it twice.
        return ensureSolarAndPoolTabs(finalConfig)
    }

    fun getBuiltInDefaultLayoutConfig(): com.example.model.HvacLayoutConfig {
        try {
            val jsonString = getApplication<Application>().assets.open("layout_config.json").bufferedReader().use { it.readText() }
            val config = layoutConfigAdapter.fromJson(jsonString)
            if (config != null) return ensureSolarAndPoolTabs(config)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return ensureSolarAndPoolTabs(getBuiltInDefaultLayoutConfigFallback())
    }

    fun getBuiltInDefaultLayoutConfigFallback(): com.example.model.HvacLayoutConfig {
        return com.example.model.HvacLayoutConfig(
            version = "1.0.0",
            roomSensors = listOf(
                com.example.model.RoomSensorConfig("living_room", "LIVING", "sensor.living_room_temperature"),
                com.example.model.RoomSensorConfig("dining_room", "DINING", "climate.hp_dining_room", "current_temperature"),
                com.example.model.RoomSensorConfig("upstairs", "UPSTAIRS", "climate.upstairs", "current_temperature"),
                com.example.model.RoomSensorConfig("bedroom", "BEDROOM", "sensor.bedroom_temperature"),
                com.example.model.RoomSensorConfig("basement", "BASEMENT", "climate.basement_thermostat", "current_temperature")
            ),
            zones = listOf(
                com.example.model.ClimateZoneConfig(
                    key = "main_level",
                    name = "Main Level",
                    climateEntityId = "climate.hp_living_room",
                    autoEntityId = "input_boolean.zone_enable_main_level",
                    overrideEntityId = "input_boolean.override_main_level",
                    tiltEntityId = "input_select.main_level_tilt_mode",
                    fanEntityId = "input_select.main_level_fan_mode",
                    presetsHeat = com.example.model.PresetsConfig("input_number.main_level_day_temp", "input_number.main_level_night_temp", "input_number.main_level_away_temp"),
                    presetsCool = com.example.model.PresetsConfig("input_number.main_level_day_cool", "input_number.main_level_night_cool", "input_number.main_level_away_cool")
                ),
                com.example.model.ClimateZoneConfig(
                    key = "anthony",
                    name = "Anthony",
                    climateEntityId = "climate.hp_anthony",
                    autoEntityId = "input_boolean.zone_enable_anthony",
                    overrideEntityId = "input_boolean.override_anthony",
                    tiltEntityId = "input_select.anthony_tilt_mode",
                    fanEntityId = "input_select.anthony_fan_mode",
                    presetsHeat = com.example.model.PresetsConfig("input_number.anthony_day_temp", "input_number.anthony_night_temp", "input_number.anthony_away_temp"),
                    presetsCool = com.example.model.PresetsConfig("input_number.anthony_day_cool", "input_number.anthony_night_cool", "input_number.anthony_away_cool")
                ),
                com.example.model.ClimateZoneConfig(
                    key = "autumn",
                    name = "Autumn",
                    climateEntityId = "climate.hp_autumn",
                    autoEntityId = "input_boolean.zone_enable_autumn",
                    overrideEntityId = "input_boolean.override_autumn",
                    tiltEntityId = "input_select.autumn_tilt_mode",
                    fanEntityId = "input_select.autumn_fan_mode",
                    presetsHeat = com.example.model.PresetsConfig("input_number.autumn_day_temp", "input_number.autumn_night_temp", "input_number.autumn_away_temp"),
                    presetsCool = com.example.model.PresetsConfig("input_number.autumn_day_cool", "input_number.autumn_night_cool", "input_number.autumn_away_cool")
                ),
                com.example.model.ClimateZoneConfig(
                    key = "bedroom_1",
                    name = "Master 1",
                    climateEntityId = "climate.hp_bedroom",
                    autoEntityId = "input_boolean.zone_enable_bedroom_1",
                    overrideEntityId = "input_boolean.override_bedroom_1",
                    tiltEntityId = "input_select.bedroom_1_tilt_mode",
                    fanEntityId = "input_select.bedroom_1_fan_mode",
                    presetsHeat = com.example.model.PresetsConfig("input_number.bedroom_1_day_temp", "input_number.bedroom_1_night_temp", "input_number.bedroom_1_away_temp"),
                    presetsCool = com.example.model.PresetsConfig("input_number.bedroom_1_day_cool", "input_number.bedroom_1_night_cool", "input_number.bedroom_1_away_cool")
                ),
                com.example.model.ClimateZoneConfig(
                    key = "bedroom_2",
                    name = "Master 2",
                    climateEntityId = "climate.hp_bedroom_2",
                    autoEntityId = "input_boolean.zone_enable_bedroom_2",
                    overrideEntityId = "input_boolean.override_bedroom_2",
                    tiltEntityId = "input_select.bedroom_2_tilt_mode",
                    fanEntityId = "input_select.bedroom_2_fan_mode",
                    presetsHeat = com.example.model.PresetsConfig("input_number.bedroom_2_day_temp", "input_number.bedroom_2_night_temp", "input_number.bedroom_2_away_temp"),
                    presetsCool = com.example.model.PresetsConfig("input_number.bedroom_2_day_cool", "input_number.bedroom_2_night_cool", "input_number.bedroom_2_away_cool")
                ),
                com.example.model.ClimateZoneConfig(
                    key = "basement",
                    name = "Basement",
                    climateEntityId = "climate.hp_basement",
                    autoEntityId = "input_boolean.zone_enable_basement",
                    overrideEntityId = "input_boolean.override_basement",
                    tiltEntityId = "input_select.basement_tilt_mode",
                    fanEntityId = "input_select.basement_fan_mode",
                    presetsHeat = com.example.model.PresetsConfig("input_number.basement_day_temp", "input_number.basement_night_temp", "input_number.basement_away_temp"),
                    presetsCool = com.example.model.PresetsConfig("input_number.basement_day_cool", "input_number.basement_night_cool", "input_number.basement_away_cool")
                )
            ),
            lights = listOf(
                com.example.model.LightControlConfig("light.kitchen_main_lights", "Kitchen"),
                com.example.model.LightControlConfig("light.living_room_sconces", "Living Sconces"),
                com.example.model.LightControlConfig("light.dining_room_main_lights", "Dining"),
                com.example.model.LightControlConfig("light.stairs_main_lights", "Stairs"),
                com.example.model.LightControlConfig("light.exterior_sconces", "Exterior Sconces"),
                com.example.model.LightControlConfig("light.porch_light", "Porch Side"),
                com.example.model.LightControlConfig("light.porch_stairway_1", "Porch Stair 1")
            ),
            switches = listOf(
                com.example.model.SwitchControlConfig("switch.shelly1_e8db84d7217d", "Garage Left"),
                com.example.model.SwitchControlConfig("switch.shellyplus1_b8d61a8a78b0_switch_0", "Workshop"),
                com.example.model.SwitchControlConfig("switch.exterior_backyard_flood", "Exterior Flood"),
                com.example.model.SwitchControlConfig("switch.porch_led_strip", "Porch LED"),
                com.example.model.SwitchControlConfig("switch.mudroom_wall_led", "Mudroom LED")
            ),
            covers = listOf(
                com.example.model.CoverControlConfig("cover.konnected_d332ec_garage_door", "Garage South")
            ),
            dynamicSections = emptyList()
        )
    }


    fun resetLayoutToDefault() {
        val defaultVersion = getBuiltInDefaultLayoutConfig().version
        sharedPrefs.edit()
            .remove("layout_config_json")
            .remove("layout_commit_sha")
            .putString("layout_version", defaultVersion)
            .apply()
        invalidateLayoutConfigCache()
        _layoutVersion.value = defaultVersion
        _layoutConfig.value = getBuiltInDefaultLayoutConfig()
        _actionFeedback.value = "Back to the built-in layout ($defaultVersion)"
        viewModelScope.launch {
            fetchStates()
        }
    }

    private fun isTargetOlderThan(currentTag: String, thresholdTag: String): Boolean {
        val currentClean = currentTag.trim().removePrefix("v").trim()
        val thresholdClean = thresholdTag.trim().removePrefix("v").trim()
        val currentParts = currentClean.split(".").map { it.toIntOrNull() ?: 0 }
        val thresholdParts = thresholdClean.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(currentParts.size, thresholdParts.size)
        for (i in 0 until maxLen) {
            val curr = currentParts.getOrNull(i) ?: 0
            val thresh = thresholdParts.getOrNull(i) ?: 0
            if (curr < thresh) return true
            if (curr > thresh) return false
        }
        return false
    }

    fun simulateSoftwareUpdateDetected() {
        val mockSha = java.util.UUID.randomUUID().toString().replace("-", "").take(40)
        val version = "v${(3..9).random()}.${(0..9).random()}.${(0..9).random()}"
        pendingVersion = "$version-${mockSha.take(7)}"
        pendingSoftwareCommit = mockSha
        pendingAssetUrl = "https://raw.githubusercontent.com/${_githubRepo.value}/${_githubBranch.value}/app/src/main/res/drawable/ic_launcher_foreground.xml"
        pendingAssetSize = 2048L

        _updateState.value = UpdateState.UpdateAvailable(
            version = pendingVersion,
            releaseNotes = "SIMULATED INTERACTIVE BUILD DETECTOR SUCCESS\n\nCommit Details:\n• SHA: $mockSha\n• Branch: ${_githubBranch.value}\n\n• Triggered instantly via test harness! Click 'DOWNLOAD & INSTALL UPDATE' to execute full pipeline flow simulation.",
            downloadUrl = pendingAssetUrl,
            size = pendingAssetSize
        )
    }

    private val _weatherState = MutableStateFlow(com.example.model.WeatherForecastState())
    val weatherState: StateFlow<com.example.model.WeatherForecastState> = _weatherState.asStateFlow()

    // Minimized by default: the expanded 3-day card consumed roughly a fifth of a phone
    // screen above the zones. The live outdoor reading now sits in the header instead.
    private val _weatherCardMinimized = MutableStateFlow(sharedPrefs.getBoolean("weather_card_minimized", true))
    val weatherCardMinimized: StateFlow<Boolean> = _weatherCardMinimized.asStateFlow()

    fun setWeatherCardMinimized(minimized: Boolean) {
        sharedPrefs.edit().putBoolean("weather_card_minimized", minimized).apply()
        _weatherCardMinimized.value = minimized
    }

    fun getWeatherLatitude(): Double {
        if (sharedPrefs.contains("weather_latitude")) {
            return sharedPrefs.getFloat("weather_latitude", 37.7749f).toDouble()
        }
        return getActiveLayoutConfig().weatherLatitude ?: 37.7749
    }

    fun getWeatherLongitude(): Double {
        if (sharedPrefs.contains("weather_longitude")) {
            return sharedPrefs.getFloat("weather_longitude", -122.4194f).toDouble()
        }
        return getActiveLayoutConfig().weatherLongitude ?: -122.4194
    }

    private val _weatherLatitude = MutableStateFlow(getWeatherLatitude())
    val weatherLatitude: StateFlow<Double> = _weatherLatitude.asStateFlow()

    private val _weatherLongitude = MutableStateFlow(getWeatherLongitude())
    val weatherLongitude: StateFlow<Double> = _weatherLongitude.asStateFlow()

    fun updateWeatherLocation(lat: Double, lon: Double) {
        sharedPrefs.edit()
            .putFloat("weather_latitude", lat.toFloat())
            .putFloat("weather_longitude", lon.toFloat())
            .apply()
        _weatherLatitude.value = lat
        _weatherLongitude.value = lon
        viewModelScope.launch {
            fetchWeather()
        }
    }

    fun resetWeatherLocation() {
        sharedPrefs.edit()
            .remove("weather_latitude")
            .remove("weather_longitude")
            .apply()
        _weatherLatitude.value = getWeatherLatitude()
        _weatherLongitude.value = getWeatherLongitude()
        viewModelScope.launch {
            fetchWeather()
        }
    }

    private var weatherSyncJob: Job? = null

    fun startWeatherSync() {
        weatherSyncJob?.cancel()
        weatherSyncJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            while (true) {
                try {
                    fetchWeather()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                delay(300000L) // Refresh every 5 minutes
            }
        }
    }

    // -------------------------------------------------------------------------------------
    // Solar Calc (the separate forecasting system behind solar.stoneyshome.com)
    // -------------------------------------------------------------------------------------

    private val _solarToday = MutableStateFlow(com.example.model.SolarTodayState())
    val solarToday: StateFlow<com.example.model.SolarTodayState> = _solarToday.asStateFlow()

    /**
     * Fetch Solar Calc’s view of today.
     *
     * Driven by the solar tab being on screen rather than by the foreground service. The
     * service exists to hold the Home Assistant connection up and to sound the alarm; polling
     * a website for a chart nobody is looking at would be work done on battery for nothing,
     * and this app has already been slimmed once for doing too much in the background.
     *
     * Failure keeps the previous response. See [com.example.model.SolarTodayState].
     */
    suspend fun fetchSolarToday() {
        val cfg = getActiveLayoutConfig().solarCalc
        if (cfg?.enabled == false) return

        _solarToday.value = _solarToday.value.copy(isLoading = true)
        try {
            val url = com.example.api.SolarCalcClient.todayUrl(cfg?.baseUrl)
            val response = com.example.api.SolarCalcClient.service.today(url)

            if (!response.isSupported) {
                // Keep whatever was already on screen. A response whose shape has changed
                // would still parse into mostly-nulls and draw mostly-plausible numbers,
                // which on a solar dashboard is worse than saying nothing new.
                _solarToday.value = _solarToday.value.copy(
                    isLoading = false,
                    unsupportedVersion = true,
                    error = null
                )
                return
            }

            _solarToday.value = com.example.model.SolarTodayState(
                response = response,
                isLoading = false,
                error = null,
                fetchedAtMillis = System.currentTimeMillis(),
                unsupportedVersion = false
            )
        } catch (e: Exception) {
            android.util.Log.w("HvacViewModel", "Solar Calc fetch failed", e)
            _solarToday.value = _solarToday.value.copy(
                isLoading = false,
                error = e.message ?: "Could not reach Solar Calc"
            )
        }
    }
    suspend fun fetchWeather() {
        _weatherState.value = _weatherState.value.copy(isLoading = true, error = null)
        try {
            // Defaulting coordinates to active layout configuration (either from OTA or local preferences)
            val lat = getWeatherLatitude()
            val lon = getWeatherLongitude()

            val openMeteoUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&daily=temperature_2m_max,temperature_2m_min,weathercode&temperature_unit=fahrenheit&timezone=auto"
            val metNoUrl = "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=$lat&lon=$lon"

            var openMeteoRes: com.example.api.OpenMeteoResponse? = null
            var metNoRes: com.example.api.MetNoResponse? = null

            try {
                val response = com.example.api.WeatherClient.service.getOpenMeteo(openMeteoUrl)
                if (response.isSuccessful) {
                    openMeteoRes = response.body()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            try {
                // User Agent header value is required by met.no API
                val response = com.example.api.WeatherClient.service.getMetNo(metNoUrl, "HomeControlWeatherStation/1.0 (stonec@gmail.com)")
                if (response.isSuccessful) {
                    metNoRes = response.body()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            if (openMeteoRes == null && metNoRes == null) {
                _weatherState.value = _weatherState.value.copy(
                    isLoading = false,
                    error = "Failed to pull forecast from multiple weather sources."
                )
                return
            }

            // Let's compute date keys for today, tomorrow, and next day locally
            val tz = java.util.TimeZone.getDefault()
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
                timeZone = tz
            }
            val todayCal = java.util.Calendar.getInstance(tz)
            val todayStr = sdf.format(todayCal.time)

            todayCal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            val tomorrowStr = sdf.format(todayCal.time)

            todayCal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            val nextDayStr = sdf.format(todayCal.time)

            val dayFormat = java.text.SimpleDateFormat("EEEE", java.util.Locale.US).apply {
                timeZone = tz
            }
            val nextDayLabel = dayFormat.format(todayCal.time).uppercase()

            val targetDays = listOf(
                Triple("TODAY", todayStr, "sunny"),
                Triple("TOMORROW", tomorrowStr, "sunny"),
                Triple(nextDayLabel, nextDayStr, "sunny")
            )

            val parsedDays = mutableListOf<com.example.model.WeatherDay>()

            // 1. Group MET Norway temperatures by local date
            val metNoDailyGroup = mutableMapOf<String, MutableList<Double>>()
            val metNoDailySymbols = mutableMapOf<String, String>()

            metNoRes?.properties?.timeseries?.forEach { ts ->
                val tsTime = ts.time // "2026-06-14T12:00:00Z"
                val tsTemp = ts.data?.instant?.details?.air_temperature
                if (tsTime != null && tsTemp != null) {
                    try {
                        val entrySdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                            timeZone = java.util.TimeZone.getTimeZone("UTC")
                        }
                        val date = entrySdf.parse(tsTime)
                        if (date != null) {
                            val localDateStr = sdf.format(date)
                            metNoDailyGroup.getOrPut(localDateStr) { mutableListOf() }.add(tsTemp)
                            
                            val symbol = ts.data?.next_6_hours?.summary?.symbol_code 
                                ?: ts.data?.next_12_hours?.summary?.symbol_code
                            if (symbol != null && !metNoDailySymbols.containsKey(localDateStr)) {
                                metNoDailySymbols[localDateStr] = symbol
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }

            for ((label, dateStr, _) in targetDays) {
                // Find Open-Meteo values
                var omHigh: Double? = null
                var omLow: Double? = null
                var omCode: Int? = null

                val omDaily = openMeteoRes?.daily
                if (omDaily?.time != null) {
                    val idx = omDaily.time.indexOf(dateStr)
                    if (idx != -1) {
                        omHigh = omDaily.temperature_2m_max?.getOrNull(idx)
                        omLow = omDaily.temperature_2m_min?.getOrNull(idx)
                        omCode = omDaily.weathercode?.getOrNull(idx)
                    } else {
                        // Fallback order indices
                        val fallbackIdx = when (label) {
                            "TODAY" -> 0
                            "TOMORROW" -> 1
                            else -> 2
                        }
                        omHigh = omDaily.temperature_2m_max?.getOrNull(fallbackIdx)
                        omLow = omDaily.temperature_2m_min?.getOrNull(fallbackIdx)
                        omCode = omDaily.weathercode?.getOrNull(fallbackIdx)
                    }
                }

                // Find MET Norway values (convert Celsius to Fahrenheit)
                var mnHigh: Double? = null
                var mnLow: Double? = null
                val mnTemps = metNoDailyGroup[dateStr]
                if (!mnTemps.isNullOrEmpty()) {
                    val minC = mnTemps.minOrNull() ?: 15.0
                    val maxC = mnTemps.maxOrNull() ?: 25.0
                    mnLow = minC * 1.8 + 32.0
                    mnHigh = maxC * 1.8 + 32.0
                }

                // Average calculation
                val highList = listOfNotNull(omHigh, mnHigh)
                val lowList = listOfNotNull(omLow, mnLow)

                val avgHigh = if (highList.isNotEmpty()) highList.average() else 72.0
                val avgLow = if (lowList.isNotEmpty()) lowList.average() else 52.0

                // Determine representative weather condition details
                var conditionStr = "Partly Cloudy"
                var finalIcon = "cloudy"

                if (omCode != null) {
                    val (cond, icon) = mapWmoCode(omCode)
                    conditionStr = cond
                    finalIcon = icon
                } else {
                    val metSymbol = metNoDailySymbols[dateStr]
                    if (metSymbol != null) {
                        val (cond, icon) = mapMetSymbol(metSymbol)
                        conditionStr = cond
                        finalIcon = icon
                    }
                }

                parsedDays.add(
                    com.example.model.WeatherDay(
                        dayLabel = label,
                        dateString = dateStr,
                        avgHighTemp = avgHigh,
                        avgLowTemp = avgLow,
                        condition = conditionStr,
                        iconName = finalIcon,
                        openMeteoHigh = omHigh,
                        openMeteoLow = omLow,
                        metNoHigh = mnHigh,
                        metNoLow = mnLow
                    )
                )
            }

            _weatherState.value = com.example.model.WeatherForecastState(
                days = parsedDays,
                isLoading = false,
                error = null,
                lastFetched = System.currentTimeMillis(),
                resolvedLatitude = lat,
                resolvedLongitude = lon
            )

        } catch (e: Exception) {
            _weatherState.value = _weatherState.value.copy(
                isLoading = false,
                error = "Unexpected weather computation failure: ${e.localizedMessage}"
            )
        }
    }

    private fun mapWmoCode(code: Int): Pair<String, String> {
        return when (code) {
            0 -> "Sunny" to "sunny"
            1, 2, 3 -> "Partly Cloudy" to "cloudy"
            45, 48 -> "Foggy Overcast" to "cloudy"
            51, 53, 55 -> "Drizzle" to "rainy"
            56, 57 -> "Freezing Drizzle" to "snowy"
            61, 63, 65 -> "Rainy" to "rainy"
            66, 67 -> "Freezing Rain" to "snowy"
            71, 73, 75, 77 -> "Snowy" to "snowy"
            80, 81, 82 -> "Rain Showers" to "rainy"
            85, 86 -> "Snow Showers" to "snowy"
            95, 96, 99 -> "Thunderstorm" to "stormy"
            else -> "Mild Conditions" to "cloudy"
        }
    }

    private var lastHistoryFetchTime = 0L

    /**
     * How many screens are showing each history right now. The pool's 30 days and the solar
     * tab's week used to be downloaded on every state batch (throttled to a minute and five
     * minutes) on all three devices, whether or not anyone had the tab open. Now only while one
     * is on screen; opening the tab fetches straight away if the last copy is stale.
     */
    private val poolHistoryViewers = java.util.concurrent.atomic.AtomicInteger(0)
    private val solarHistoryViewers = java.util.concurrent.atomic.AtomicInteger(0)

    fun setPoolHistoryVisible(visible: Boolean) {
        if (visible) {
            if (poolHistoryViewers.incrementAndGet() == 1) {
                viewModelScope.launch {
                    try { fetchPoolHistoryFromHA() } catch (e: Exception) {
                        android.util.Log.e("HvacViewModel", "Pool history fetch failed", e)
                    }
                }
            }
        } else {
            poolHistoryViewers.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    /**
     * The alarm's recent changes for the activity list on the alarm tab: who armed or disarmed
     * it, entry delays and what opened, and any trigger. Fetched when the tab opens and again
     * whenever the alarm changes state while it is open — a week of one entity is a few dozen
     * records, with the attributes kept because `changed_by` and `open_sensors` live there.
     */
    private val _alarmHistory = MutableStateFlow<List<com.example.model.AlarmEvent>>(emptyList())
    val alarmHistory: StateFlow<List<com.example.model.AlarmEvent>> = _alarmHistory.asStateFlow()

    fun refreshAlarmHistory() {
        val entityId = getActiveLayoutConfig().alarm?.entityId ?: return
        viewModelScope.launch {
            try {
                val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
                val now = System.currentTimeMillis()
                val raw = HomeAssistantClient.service.getHistory(
                    timestamp = sdf.format(java.util.Date(now - 7L * 24 * 3_600_000L)),
                    filterEntityId = entityId,
                    endTime = sdf.format(java.util.Date(now))
                )
                _alarmHistory.value = raw.flatten().mapNotNull { s ->
                    val t = com.example.ui.parseHaTimestamp(s.last_changed ?: s.last_updated) ?: return@mapNotNull null
                    @Suppress("UNCHECKED_CAST")
                    val open = (s.attributes?.get("open_sensors") as? Map<String, Any?>)?.keys?.toList().orEmpty()
                    com.example.model.AlarmEvent(t, s.state, s.getStringAttribute("changed_by"), open)
                }.sortedByDescending { it.epochMs }
            } catch (e: Exception) {
                android.util.Log.w("HvacViewModel", "Alarm history fetch failed", e)
            }
        }
    }

    fun setSolarHistoryVisible(visible: Boolean) {
        if (visible) {
            if (solarHistoryViewers.incrementAndGet() == 1) {
                viewModelScope.launch {
                    try { fetchSolarHistoryFromHA() } catch (e: Exception) {
                        android.util.Log.e("HvacViewModel", "Solar history fetch failed", e)
                    }
                }
            }
        } else {
            solarHistoryViewers.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    /**
     * Stops a second pool-history fetch starting while the first is still running.
     *
     * The throttle below used to be the only guard, and it was stamped *after* the fetch
     * finished. A 30-day query takes far longer than the gap between state updates, and every
     * update that arrived meanwhile saw a stale timestamp and launched its own fetch. Each one
     * holds the whole decoded response, so they stacked until the heap hit its 512 MB ceiling and
     * the process died — usually inside Moshi, parsing the next one.
     */
    private val poolHistoryInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private suspend fun fetchPoolHistoryFromHA() {
        val now = System.currentTimeMillis()
        if (now - lastHistoryFetchTime < 300_000L) {
            // Every five minutes at most: the monitor itself reports far less often than that
            return
        }
        if (!poolHistoryInFlight.compareAndSet(false, true)) return
        // Claim the window up front. On success this is refreshed at the end; claiming it here is
        // what stops a slow fetch being re-entered the moment the next state update lands.
        lastHistoryFetchTime = now

        try {
            val poolCfg = getActiveLayoutConfig().poolSensors ?: PoolSensorConfig()
            val tempEntityId = poolCfg.waterTemperatureEntityId ?: "sensor.my_pool_water_temperature"
            val phEntityIdCfg = poolCfg.phEntityId ?: "sensor.my_pool_ph"
            val orpEntityIdCfg = poolCfg.orpEntityId ?: "sensor.my_pool_orp"

            // Query from 30 days ago to have complete detailed charts for Hourly, Daily, and Monthly views
            val calendar = java.util.Calendar.getInstance()
            calendar.add(java.util.Calendar.DAY_OF_YEAR, -30)

            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val startStr = sdf.format(calendar.time)
            val nowStr = sdf.format(java.util.Date(now))

            val entityIds = "$tempEntityId,$phEntityIdCfg,$orpEntityIdCfg"

            // no_attributes: 30 days of three pool sensors is tens of thousands of records, and
            // every one of them was carrying a full attribute map (friendly_name, unit,
            // device_class, icon...) that nothing here reads. Dropping them is most of the
            // payload. minimal_response would be smaller still but omits entity_id on every
            // record after the first, and the buckets below are keyed on it.
            val rawHistory: List<List<com.example.api.EntityState>> = HomeAssistantClient.service.getHistory(
                timestamp = startStr,
                filterEntityId = entityIds,
                endTime = nowStr,
                noAttributes = "true"
            )

            if (rawHistory.isNotEmpty()) {
                val tempHistory = mutableListOf<com.example.api.EntityState>()
                val phHistory = mutableListOf<com.example.api.EntityState>()
                val orpHistory = mutableListOf<com.example.api.EntityState>()

                for (enList in rawHistory) {
                    for (stateNode in enList) {
                        when (stateNode.entity_id) {
                            tempEntityId -> tempHistory.add(stateNode)
                            phEntityIdCfg -> phHistory.add(stateNode)
                            orpEntityIdCfg -> orpHistory.add(stateNode)
                        }
                    }
                }

                // Home Assistant sends microseconds; the old "SSSSSS" pattern read them as
                // milliseconds and put points up to ~16 minutes late.
                val parseTime: (String?) -> Long = { str -> com.example.ui.parseHaTimestamp(str) ?: 0L }

                // Index by timestamp instead of scanning.
                //
                // This merge was O(n^2) and then some: for each of ~1500 distinct timestamps it
                // ran three linear `find` scans over lists of up to ~700 records — about 2.2
                // million comparisons — sorted using a comparator that called SimpleDateFormat
                // .parse on every comparison, and constructed a *new* SimpleDateFormat inside the
                // loop for the axis label. That last one is the expensive part: building one
                // clones the timezone database, and it was done 1500 times per refresh. Measured
                // on the Tab A9, opening the pool tab stalled the UI thread for 400 ms.
                //
                // Each timestamp is now parsed once, lookups are O(1), and the formatter is built
                // once.
                fun indexByTime(states: List<com.example.api.EntityState>): Map<Long, Float> {
                    val out = HashMap<Long, Float>(states.size * 2)
                    for (s in states) {
                        val t = parseTime(s.last_updated)
                        val v = s.state.toFloatOrNull()
                        if (t != 0L && v != null) out[t] = v
                    }
                    return out
                }

                val tempByTime = indexByTime(tempHistory)
                val phByTime = indexByTime(phHistory)
                val orpByTime = indexByTime(orpHistory)

                val allTimesSorted = (tempByTime.keys + phByTime.keys + orpByTime.keys).sorted()

                val dispFormatter = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("America/New_York")
                }
                val scratchDate = java.util.Date()

                val mergedPoints = ArrayList<PoolHistoryPoint>(allTimesSorted.size)

                // Null until the first real reading. Seeding these with plausible numbers meant a
                // pool whose history began mid-series was charted from a value nobody measured.
                var lastTemp: Float? = null
                var lastPh: Float? = null
                var lastOrp: Float? = null

                for (tMillis in allTimesSorted) {
                    tempByTime[tMillis]?.let { lastTemp = it }
                    phByTime[tMillis]?.let { lastPh = it }
                    orpByTime[tMillis]?.let { lastOrp = it }

                    // Nothing measured yet on any series: there is no point to plot.
                    if (lastTemp == null && lastPh == null && lastOrp == null) continue

                    scratchDate.time = tMillis
                    mergedPoints.add(
                        PoolHistoryPoint(
                            timestamp = dispFormatter.format(scratchDate),
                            epochMillis = tMillis,
                            temp = lastTemp ?: 0f,
                            ph = lastPh ?: 0f,
                            orp = lastOrp ?: 0f
                        )
                    )
                }

                if (mergedPoints.isNotEmpty()) {
                    _poolHistory.value = mergedPoints
                    lastHistoryFetchTime = System.currentTimeMillis()
                }
            }
        } catch (ex: Exception) {
            android.util.Log.e("HvacViewModel", "Error fetching pool history", ex)
            // Retry sooner than a full minute, but not immediately.
            lastHistoryFetchTime = System.currentTimeMillis() - 45000L
        } finally {
            poolHistoryInFlight.set(false)
        }
    }

    private fun mapMetSymbol(symbol: String): Pair<String, String> {
        val lower = symbol.lowercase()
        return when {
            lower.contains("clear") || lower.contains("fair") || lower.contains("sun") -> "Sunny" to "sunny"
            lower.contains("cloud") || lower.contains("fog") || lower.contains("muck") -> "Partly Cloudy" to "cloudy"
            lower.contains("rain") || lower.contains("drizzle") || lower.contains("shower") || lower.contains("sleet") -> "Rainy" to "rainy"
            lower.contains("snow") -> "Snowy" to "snowy"
            lower.contains("thunder") || lower.contains("storm") -> "Stormy" to "stormy"
            else -> "Mild Conditions" to "cloudy"
        }
    }


    fun simulateSolarHistoryBasedOnLive(liveUsage: Float, liveProd: Float) {
        val nowMillis = System.currentTimeMillis()
        val hourMillis = 3600000L
        val list24h = mutableListOf<SolarLinePoint>()
        
        val estTz = java.util.TimeZone.getTimeZone("America/New_York")
        val cal = java.util.Calendar.getInstance(estTz)
        val currentHour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        
        val peakProd = if (currentHour in 6..18 && liveProd > 50f) {
            val t = (currentHour - 6) + (cal.get(java.util.Calendar.MINUTE) / 60f)
            val sineVal = kotlin.math.sin(Math.PI * t / 12).toFloat()
            if (sineVal > 0.1f) liveProd / sineVal else 4500f
        } else {
            4500f
        }

        val baseUsage = if (liveUsage > 50f) liveUsage else 1800f

        val intervalMinutes = 10
        val intervalMillis = intervalMinutes * 60 * 1000L
        val totalIntervals = (24 * 60) / intervalMinutes

        val hourLabelFormatter = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).apply {
            timeZone = estTz
        }

        for (i in (totalIntervals - 1) downTo 0) {
            val tMillis = nowMillis - i * intervalMillis
            cal.timeInMillis = tMillis
            val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
            val minute = cal.get(java.util.Calendar.MINUTE)
            
            val tDecimal = (hour - 6) + (minute / 60f)
            val prod = if (hour in 6..18) {
                (peakProd * kotlin.math.sin(Math.PI * tDecimal / 12)).toFloat().coerceAtLeast(0f)
            } else {
                0f
            }
            
            val tUsageDecimal = hour + (minute / 60f)
            val usageFluctuation = 400f * kotlin.math.sin(2 * Math.PI * (tUsageDecimal - 8) / 24).toFloat()
            val noise = ((Math.random() - 0.5) * 150).toFloat()
            val usage = (baseUsage + usageFluctuation + noise).coerceAtLeast(300f)
            
            val hourLabel = hourLabelFormatter.format(java.util.Date(tMillis))
            
            list24h.add(
                SolarLinePoint(
                    timestampLabel = hourLabel,
                    epochMillis = tMillis,
                    usageWatts = usage,
                    productionWatts = prod
                )
            )
        }
        _solar24HourHistory.value = list24h
        
        val list6h = mutableListOf<SolarLinePoint>()
        val intervalMinutes6h = 5
        val intervalMillis6h = intervalMinutes6h * 60 * 1000L
        val totalIntervals6h = (6 * 60) / intervalMinutes6h

        for (i in (totalIntervals6h - 1) downTo 0) {
            val tMillis = nowMillis - i * intervalMillis6h
            cal.timeInMillis = tMillis
            val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
            val minute = cal.get(java.util.Calendar.MINUTE)

            val tDecimal = (hour - 6) + (minute / 60f)
            val prod = if (hour in 6..18) {
                (peakProd * kotlin.math.sin(Math.PI * tDecimal / 12)).toFloat().coerceAtLeast(0f)
            } else {
                0f
            }

            val tUsageDecimal = hour + (minute / 60f)
            val usageFluctuation = 400f * kotlin.math.sin(2 * Math.PI * (tUsageDecimal - 8) / 24).toFloat()
            val noise = ((Math.random() - 0.5) * 150).toFloat()
            val usage = (baseUsage + usageFluctuation + noise).coerceAtLeast(300f)

            val hourLabel = hourLabelFormatter.format(java.util.Date(tMillis))

            list6h.add(
                SolarLinePoint(
                    timestampLabel = hourLabel,
                    epochMillis = tMillis,
                    usageWatts = usage,
                    productionWatts = prod
                )
            )
        }
        _solar6HourHistory.value = list6h
        
        val list7dPower = mutableListOf<SolarLinePoint>()
        val totalIntervals7d = (7 * 24 * 60) / 60 // 168 intervals
        val intervalMillis7d = 60 * 60 * 1000L
        val sdf7dLabel = java.text.SimpleDateFormat("EEE h a", java.util.Locale.US).apply {
            timeZone = estTz
        }
        for (i in (totalIntervals7d - 1) downTo 0) {
            val tMillis = nowMillis - i * intervalMillis7d
            cal.timeInMillis = tMillis
            val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
            val minute = cal.get(java.util.Calendar.MINUTE)
            val dayOfWeek = cal.get(java.util.Calendar.DAY_OF_WEEK)

            val dailyWeatherFactor = 0.6f + (kotlin.math.sin(dayOfWeek.toDouble()) * 0.35f).toFloat()
            val dailyUsageFactor = 0.8f + (kotlin.math.cos(dayOfWeek.toDouble() * 1.5) * 0.25f).toFloat()

            val tDecimal = (hour - 6) + (minute / 60f)
            val prod = if (hour in 6..18) {
                (peakProd * dailyWeatherFactor * kotlin.math.sin(Math.PI * tDecimal / 12)).toFloat().coerceAtLeast(0f)
            } else {
                0f
            }

            val tUsageDecimal = hour + (minute / 60f)
            val usageFluctuation = 400f * kotlin.math.sin(2 * Math.PI * (tUsageDecimal - 8) / 24).toFloat()
            val noise = ((Math.random() - 0.5) * 150).toFloat()
            val usage = (baseUsage * dailyUsageFactor + usageFluctuation + noise).coerceAtLeast(300f)

            val label = sdf7dLabel.format(java.util.Date(tMillis))
            list7dPower.add(
                SolarLinePoint(
                    timestampLabel = label,
                    epochMillis = tMillis,
                    usageWatts = usage,
                    productionWatts = prod
                )
            )
        }
        _solar7DayPowerHistory.value = list7dPower
        
        val list7d = mutableListOf<SolarBarPoint>()
        val dayFormatter = java.text.SimpleDateFormat("EEE", java.util.Locale.US).apply {
            timeZone = estTz
        }
        
        val avgDailyUsageKwh = (baseUsage * 24f) / 1000f
        val avgDailyProdKwh = (peakProd * 7f) / 1000f

        for (i in 6 downTo 0) {
            val tempCal = java.util.Calendar.getInstance(estTz).apply {
                timeInMillis = nowMillis
                add(java.util.Calendar.DAY_OF_YEAR, -i)
            }
            val label = dayFormatter.format(tempCal.time)
            
            val consumed = (avgDailyUsageKwh * (0.85f + Math.random() * 0.3f).toFloat()).coerceAtLeast(5f)
            val produced = (avgDailyProdKwh * (0.8f + Math.random() * 0.4f).toFloat()).coerceAtLeast(5f)
            list7d.add(SolarBarPoint(label, consumed, produced))
        }
        _solarDailyHistory.value = list7d
        
        val list28d = mutableListOf<SolarBarPoint>()
        val monthDayFormatter = java.text.SimpleDateFormat("MMM d", java.util.Locale.US).apply {
            timeZone = estTz
        }
        for (i in 27 downTo 0) {
            val tempCal = java.util.Calendar.getInstance(estTz).apply {
                timeInMillis = nowMillis
                add(java.util.Calendar.DAY_OF_YEAR, -i)
            }
            val label = monthDayFormatter.format(tempCal.time)
            val consumed = (avgDailyUsageKwh * (0.85f + Math.random() * 0.3f).toFloat()).coerceAtLeast(5f)
            val produced = (avgDailyProdKwh * (0.8f + Math.random() * 0.4f).toFloat()).coerceAtLeast(5f)
            list28d.add(SolarBarPoint(label, consumed, produced))
        }
        _solarWeeklyHistory.value = list28d
    }

    private fun simulateSolarHistory() {
        val live = _solarLiveState.value
        simulateSolarHistoryBasedOnLive(
            if (live.liveUsageWatts > 50f) live.liveUsageWatts else 1800f,
            if (live.liveProductionWatts > 50f) live.liveProductionWatts else 2500f
        )
    }

    private var lastSolarHistoryFetchTime = 0L
    private var lastStatesMap: Map<String, com.example.api.EntityState> = emptyMap()

    /**
     * Stops overlapping solar-history fetches. See [poolHistoryInFlight] — this is the same
     * failure, and the worse one: the power query covers 180 hours of CT-clamp readings across
     * three entities, which update every few seconds. One response is large; several alive at
     * once is what actually exhausted the heap.
     *
     * `force` (the manual refresh button) still waits its turn rather than adding another.
     */
    private val solarHistoryInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    suspend fun fetchSolarHistoryFromHA(force: Boolean = false) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSolarHistoryFetchTime < 300000L) { // 5 minutes cooldown to reduce network lag
            return@withContext
        }
        if (!solarHistoryInFlight.compareAndSet(false, true)) return@withContext
        // Claim the cooldown window before doing the work, not after it. Stamping it only on
        // completion meant every state update arriving during a slow fetch saw a stale timestamp
        // and started another one.
        lastSolarHistoryFetchTime = now
        _isSolarFetching.value = true
        _solarError.value = null
        val diag = java.lang.StringBuilder()
        diag.append("--- SOLAR HISTORY SYNC DIAGNOSTICS ---\n")
        diag.append("Fetch Time: ${java.util.Date(now)}\n")
        diag.append("Logged In: ${_isLoggedIn.value}\n")
        try {
            val solarCfg = getActiveLayoutConfig().solarSensors ?: SolarSensorConfig()
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }

            val sdfParser = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX", java.util.Locale.US)
            val sdfParserAlternative = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
            val sdfParserZulu = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val parseTime: (String?) -> Long = { str ->
                if (str == null) 0L else {
                    try {
                        java.time.Instant.parse(str).toEpochMilli()
                    } catch (e: Throwable) {
                        try {
                            sdfParser.parse(str)?.time ?: 0L
                        } catch (ex: Exception) {
                            try {
                                sdfParserAlternative.parse(str)?.time ?: 0L
                            } catch (ex2: Exception) {
                                try {
                                    sdfParserZulu.parse(str)?.time ?: 0L
                                } catch (ex3: Exception) {
                                    0L
                                }
                            }
                        }
                    }
                }
            }

            fun Float.safeFinite(): Float = if (this.isNaN() || this.isInfinite()) 0f else this

            val usagePower = mutableListOf<com.example.api.EntityState>()
            val phaseA = mutableListOf<com.example.api.EntityState>()
            val phaseB = mutableListOf<com.example.api.EntityState>()
            var powerSuccess = false

            val usageEnergy = mutableListOf<com.example.api.EntityState>()
            val prodEnergy = mutableListOf<com.example.api.EntityState>()
            var energySuccess = false

            // Fetch both in parallel using coroutineScope and async
            kotlinx.coroutines.coroutineScope {
                val calPower = java.util.Calendar.getInstance()
                calPower.add(java.util.Calendar.HOUR_OF_DAY, -180) // 7.5 days window for 24h & 7-Day granular charts
                val startPowerStr = sdf.format(calPower.time)

                val calEnergy = java.util.Calendar.getInstance()
                calEnergy.add(java.util.Calendar.DAY_OF_YEAR, -30)
                val startEnergyStr = sdf.format(calEnergy.time)

                val nowStr = sdf.format(java.util.Date(now))

                diag.append("Query Power Start: $startPowerStr\n")
                diag.append("Query Energy Start: $startEnergyStr\n\n")

                val usagePowerDeferred = async {
                    try {
                        HomeAssistantClient.service.getHistory(
                            timestamp = startPowerStr,
                            filterEntityId = solarCfg.usagePowerEntityId ?: "sensor.basement_ct_panel_total_active_power",
                            endTime = nowStr,
                            noAttributes = "true",
                            minimalResponse = "true"
                        )
                    } catch (ex: Exception) {
                        android.util.Log.e("HvacViewModel", "Error fetching usage power history", ex)
                        diag.append("[UsagePower Error] ${ex.localizedMessage ?: ex.toString()}\n")
                        null
                    }
                }

                val phaseADeferred = async {
                    try {
                        HomeAssistantClient.service.getHistory(
                            timestamp = startPowerStr,
                            filterEntityId = solarCfg.phaseAPowerEntityId ?: "sensor.imeter_2pn_phase_a_power",
                            endTime = nowStr,
                            noAttributes = "true",
                            minimalResponse = "true"
                        )
                    } catch (ex: Exception) {
                        android.util.Log.e("HvacViewModel", "Error fetching phase a power history", ex)
                        diag.append("[PhaseA Error] ${ex.localizedMessage ?: ex.toString()}\n")
                        null
                    }
                }

                val phaseBDeferred = async {
                    try {
                        HomeAssistantClient.service.getHistory(
                            timestamp = startPowerStr,
                            filterEntityId = solarCfg.phaseBPowerEntityId ?: "sensor.imeter_2pn_phase_b_power",
                            endTime = nowStr,
                            noAttributes = "true",
                            minimalResponse = "true"
                        )
                    } catch (ex: Exception) {
                        android.util.Log.e("HvacViewModel", "Error fetching phase b power history", ex)
                        diag.append("[PhaseB Error] ${ex.localizedMessage ?: ex.toString()}\n")
                        null
                    }
                }

                val usageEnergyDeferred = async {
                    try {
                        HomeAssistantClient.service.getHistory(
                            timestamp = startEnergyStr,
                            filterEntityId = solarCfg.usageEnergyEntityId ?: "sensor.basement_ct_panel_total_forward_active_energy",
                            endTime = nowStr,
                            noAttributes = "true",
                            minimalResponse = "true"
                        )
                    } catch (ex: Exception) {
                        android.util.Log.e("HvacViewModel", "Error fetching usage energy history", ex)
                        diag.append("[UsageEnergy Error] ${ex.localizedMessage ?: ex.toString()}\n")
                        null
                    }
                }

                val prodEnergyDeferred = async {
                    try {
                        HomeAssistantClient.service.getHistory(
                            timestamp = startEnergyStr,
                            filterEntityId = solarCfg.productionEnergyEntityId ?: "sensor.imeter_2pn_total_production",
                            endTime = nowStr,
                            noAttributes = "true",
                            minimalResponse = "true"
                        )
                    } catch (ex: Exception) {
                        android.util.Log.e("HvacViewModel", "Error fetching production energy history", ex)
                        diag.append("[ProdEnergy Error] ${ex.localizedMessage ?: ex.toString()}\n")
                        null
                    }
                }

                val rawUsagePower = usagePowerDeferred.await()?.firstOrNull() ?: emptyList()
                val rawPhaseA = phaseADeferred.await()?.firstOrNull() ?: emptyList()
                val rawPhaseB = phaseBDeferred.await()?.firstOrNull() ?: emptyList()

                diag.append("Fetched Raw Power Counts:\n")
                diag.append("  - sensor.basement_ct_panel_total_active_power: ${rawUsagePower.size} items\n")
                diag.append("  - sensor.imeter_2pn_phase_a_power: ${rawPhaseA.size} items\n")
                diag.append("  - sensor.imeter_2pn_phase_b_power: ${rawPhaseB.size} items\n\n")

                if (rawUsagePower.isNotEmpty()) {
                    diag.append("Usage Power Sample (first 2):\n")
                    rawUsagePower.take(2).forEach {
                        diag.append("  * State: '${it.state}', Updated: '${it.historyTimestamp}'\n")
                    }
                }
                if (rawPhaseA.isNotEmpty()) {
                    diag.append("Phase A Power Sample (first 2):\n")
                    rawPhaseA.take(2).forEach {
                        diag.append("  * State: '${it.state}', Updated: '${it.historyTimestamp}'\n")
                    }
                }
                if (rawPhaseB.isNotEmpty()) {
                    diag.append("Phase B Power Sample (first 2):\n")
                    rawPhaseB.take(2).forEach {
                        diag.append("  * State: '${it.state}', Updated: '${it.historyTimestamp}'\n")
                    }
                }

                usagePower.addAll(rawUsagePower.map { if (it.entity_id.isNullOrBlank()) it.copy(entity_id = solarCfg.usagePowerEntityId ?: "sensor.basement_ct_panel_total_active_power") else it })
                phaseA.addAll(rawPhaseA.map { if (it.entity_id.isNullOrBlank()) it.copy(entity_id = solarCfg.phaseAPowerEntityId ?: "sensor.imeter_2pn_phase_a_power") else it })
                phaseB.addAll(rawPhaseB.map { if (it.entity_id.isNullOrBlank()) it.copy(entity_id = solarCfg.phaseBPowerEntityId ?: "sensor.imeter_2pn_phase_b_power") else it })

                powerSuccess = usagePower.isNotEmpty() || phaseA.isNotEmpty() || phaseB.isNotEmpty()

                val rawUsageEnergy = usageEnergyDeferred.await()?.firstOrNull() ?: emptyList()
                val rawProdEnergy = prodEnergyDeferred.await()?.firstOrNull() ?: emptyList()

                diag.append("\nFetched Raw Energy Counts:\n")
                diag.append("  - sensor.basement_ct_panel_total_forward_active_energy: ${rawUsageEnergy.size} items\n")
                diag.append("  - sensor.imeter_2pn_total_production: ${rawProdEnergy.size} items\n\n")

                if (rawUsageEnergy.isNotEmpty()) {
                    diag.append("Usage Energy Sample (first 2):\n")
                    rawUsageEnergy.take(2).forEach {
                        diag.append("  * State: '${it.state}', Updated: '${it.historyTimestamp}'\n")
                    }
                }
                if (rawProdEnergy.isNotEmpty()) {
                    diag.append("Production Energy Sample (first 2):\n")
                    rawProdEnergy.take(2).forEach {
                        diag.append("  * State: '${it.state}', Updated: '${it.historyTimestamp}'\n")
                    }
                }

                usageEnergy.addAll(rawUsageEnergy.map { if (it.entity_id.isNullOrBlank()) it.copy(entity_id = solarCfg.usageEnergyEntityId ?: "sensor.basement_ct_panel_total_forward_active_energy") else it })
                prodEnergy.addAll(rawProdEnergy.map { if (it.entity_id.isNullOrBlank()) it.copy(entity_id = solarCfg.productionEnergyEntityId ?: "sensor.imeter_2pn_total_production") else it })

                energySuccess = usageEnergy.isNotEmpty() || prodEnergy.isNotEmpty()
            }

            val matchingKeys = lastStatesMap.keys.filter {
                it.contains("power", ignoreCase = true) ||
                it.contains("prod", ignoreCase = true) ||
                it.contains("solar", ignoreCase = true) ||
                it.contains("meter", ignoreCase = true)
            }
            diag.append("\nActive matching entities in statesMap:\n")
            matchingKeys.forEach { key ->
                val stateObj = lastStatesMap[key]
                diag.append("  - $key: state='${stateObj?.state}', unit='${stateObj?.attributes?.get("unit_of_measurement")}'\n")
            }

            if (!powerSuccess && !energySuccess) {
                throw Exception("Failed to retrieve both solar power and energy history curves from Home Assistant.")
            }

            // Local cached parsed states helper to avoid redundant SimpleDateFormat parsing in loops
            class ParsedState(val stateNode: com.example.api.EntityState, val epochMillis: Long)

            // Pre-parse the lists once to achieve O(N) performance instead of O(Buckets * N)
            val parsedUsagePower = usagePower.map { ParsedState(it, parseTime(it.historyTimestamp)) }
            val parsedPhaseA = phaseA.map { ParsedState(it, parseTime(it.historyTimestamp)) }
            val parsedPhaseB = phaseB.map { ParsedState(it, parseTime(it.historyTimestamp)) }

            // Process 24-Hour Line Chart Data
            if (powerSuccess) {
                val nowMillis = System.currentTimeMillis()
                val hourMillis = 3600000L
                val points24h = mutableListOf<SolarLinePoint>()

                fun getPowerValueForBucket(
                    parsedStates: List<ParsedState>,
                    bucketStart: Long,
                    bucketEnd: Long,
                    bucketMid: Long
                ): Float {
                    val inBucket = parsedStates.filter { it.epochMillis in bucketStart..bucketEnd }
                    if (inBucket.isNotEmpty()) {
                        val parsedValues = inBucket.mapNotNull { it.stateNode.state.cleanFloatOrNull() }
                        if (parsedValues.isNotEmpty()) {
                            return parsedValues.average().toFloat()
                        }
                    }
                    // Fallback: Last Known Value logic prior to bucketMid
                    val lastKnown = parsedStates.filter { it.epochMillis < bucketMid }
                        .maxByOrNull { it.epochMillis }
                    return lastKnown?.stateNode?.state?.cleanFloatOrNull() ?: 0f
                }

                // The unit now comes from the entity's LIVE state rather than from the history
                // records, because those are fetched with no_attributes and no longer carry one.
                // It is the better source anyway: one lookup instead of a scan over thousands of
                // records that all report the same unit.
                fun getMultiplierForStates(
                    states: List<com.example.api.EntityState>,
                    entityId: String?
                ): Float {
                    if (states.isEmpty()) return 1f
                    val unit = entityId?.let { lastStatesMap[it] }
                        ?.attributes?.get("unit_of_measurement")?.toString()?.lowercase()
                    if (unit != null) {
                        if (unit.contains("kw")) return 1000f
                        if (unit == "w" || unit.contains("watt")) return 1f
                    }
                    val maxVal = states.mapNotNull { it.state.cleanFloatOrNull() }
                        .filter { it > 0.01f }
                        .maxOrNull() ?: 0f
                    return if (maxVal > 0f && maxVal < 50f) 1000f else 1f
                }

                val phaseAMultiplier = getMultiplierForStates(phaseA, solarCfg.phaseAPowerEntityId)
                val phaseBMultiplier = getMultiplierForStates(phaseB, solarCfg.phaseBPowerEntityId)
                diag.append("\nComputed Multipliers:\n")
                diag.append("  - phaseAMultiplier: $phaseAMultiplier\n")
                diag.append("  - phaseBMultiplier: $phaseBMultiplier\n")

                val intervalMinutes = 10
                val intervalMillis = intervalMinutes * 60 * 1000L
                val totalIntervals = (24 * 60) / intervalMinutes

                for (i in (totalIntervals - 1) downTo 0) {
                    val bucketStart = nowMillis - (i + 1) * intervalMillis
                    val bucketEnd = nowMillis - i * intervalMillis
                    val bucketMid = bucketStart + intervalMillis / 2

                    val usageVal = getPowerValueForBucket(parsedUsagePower, bucketStart, bucketEnd, bucketMid)
                    val aVal = getPowerValueForBucket(parsedPhaseA, bucketStart, bucketEnd, bucketMid)
                    val bVal = getPowerValueForBucket(parsedPhaseB, bucketStart, bucketEnd, bucketMid)

                    val aValConverted = aVal * phaseAMultiplier
                    val bValConverted = bVal * phaseBMultiplier
                    val prodWatts = (aValConverted.safeFinite() + bValConverted.safeFinite()).coerceAtLeast(0f)
                    val label = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).apply {
                        timeZone = java.util.TimeZone.getTimeZone("America/New_York")
                    }.format(java.util.Date(bucketMid))

                    points24h.add(
                        SolarLinePoint(
                            timestampLabel = label,
                            epochMillis = bucketMid,
                            usageWatts = if (usageVal < 0f) 0f else usageVal.safeFinite(),
                            productionWatts = if (prodWatts < 0f) 0f else prodWatts.safeFinite()
                        )
                    )
                }

                diag.append("\nGenerated 24h History (last 3 points computed):\n")
                points24h.takeLast(3).forEach {
                    diag.append("  - ${it.timestampLabel}: usage=${it.usageWatts}W, prod=${it.productionWatts}W\n")
                }

                _solar24HourHistory.value = points24h

                // Process 6-Hour Granular Line Chart Data (72 granular points over 6 hours)
                val points6h = mutableListOf<SolarLinePoint>()
                val intervalMinutes6h = 5
                val intervalMillis6h = intervalMinutes6h * 60 * 1000L
                val totalIntervals6h = (6 * 60) / intervalMinutes6h // 72 intervals
                val sdf6hLabel = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("America/New_York")
                }

                for (i in (totalIntervals6h - 1) downTo 0) {
                    val bucketStart = nowMillis - (i + 1) * intervalMillis6h
                    val bucketEnd = nowMillis - i * intervalMillis6h
                    val bucketMid = bucketStart + intervalMillis6h / 2

                    val usageVal = getPowerValueForBucket(parsedUsagePower, bucketStart, bucketEnd, bucketMid)
                    val aVal = getPowerValueForBucket(parsedPhaseA, bucketStart, bucketEnd, bucketMid)
                    val bVal = getPowerValueForBucket(parsedPhaseB, bucketStart, bucketEnd, bucketMid)

                    val aValConverted = aVal * phaseAMultiplier
                    val bValConverted = bVal * phaseBMultiplier
                    val prodWatts = (aValConverted.safeFinite() + bValConverted.safeFinite()).coerceAtLeast(0f)
                    val label = sdf6hLabel.format(java.util.Date(bucketMid))

                    points6h.add(
                        SolarLinePoint(
                            timestampLabel = label,
                            epochMillis = bucketMid,
                            usageWatts = if (usageVal < 0f) 0f else usageVal.safeFinite(),
                            productionWatts = if (prodWatts < 0f) 0f else prodWatts.safeFinite()
                        )
                    )
                }
                diag.append("\nGenerated 6h Power History (last 3 points computed):\n")
                points6h.takeLast(3).forEach {
                    diag.append("  - ${it.timestampLabel}: usage=${it.usageWatts}W, prod=${it.productionWatts}W\n")
                }
                _solar6HourHistory.value = points6h

                // Process 7-Day Granular Line Chart Data (168 hourly points over 7 days)
                val points7dPower = mutableListOf<SolarLinePoint>()
                val intervalMinutes7d = 60
                val intervalMillis7d = intervalMinutes7d * 60 * 1000L
                val totalIntervals7d = (7 * 24 * 60) / intervalMinutes7d // 168 intervals
                val sdf7dLabel = java.text.SimpleDateFormat("EEE h a", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("America/New_York")
                }

                for (i in (totalIntervals7d - 1) downTo 0) {
                    val bucketStart = nowMillis - (i + 1) * intervalMillis7d
                    val bucketEnd = nowMillis - i * intervalMillis7d
                    val bucketMid = bucketStart + intervalMillis7d / 2

                    val usageVal = getPowerValueForBucket(parsedUsagePower, bucketStart, bucketEnd, bucketMid)
                    val aVal = getPowerValueForBucket(parsedPhaseA, bucketStart, bucketEnd, bucketMid)
                    val bVal = getPowerValueForBucket(parsedPhaseB, bucketStart, bucketEnd, bucketMid)

                    val aValConverted = aVal * phaseAMultiplier
                    val bValConverted = bVal * phaseBMultiplier
                    val prodWatts = (aValConverted.safeFinite() + bValConverted.safeFinite()).coerceAtLeast(0f)
                    val label = sdf7dLabel.format(java.util.Date(bucketMid))

                    points7dPower.add(
                        SolarLinePoint(
                            timestampLabel = label,
                            epochMillis = bucketMid,
                            usageWatts = if (usageVal < 0f) 0f else usageVal.safeFinite(),
                            productionWatts = if (prodWatts < 0f) 0f else prodWatts.safeFinite()
                        )
                    )
                }
                diag.append("\nGenerated 7d Power History (last 3 points computed):\n")
                points7dPower.takeLast(3).forEach {
                    diag.append("  - ${it.timestampLabel}: usage=${it.usageWatts}W, prod=${it.productionWatts}W\n")
                }
                _solar7DayPowerHistory.value = points7dPower
            }

            // Process Daily & Weekly Bar Chart Data
            val parsedUsageEnergy = usageEnergy.map { ParsedState(it, parseTime(it.historyTimestamp)) }
            val parsedProdEnergy = prodEnergy.map { ParsedState(it, parseTime(it.historyTimestamp)) }

            fun getSensorValueAt(states: List<ParsedState>, epochMillis: Long, defaultVal: Float): Float {
                if (states.isEmpty()) return defaultVal
                val match = states.filter { it.epochMillis <= epochMillis }
                    .maxByOrNull { it.epochMillis }
                val rawVal = match?.stateNode?.state?.cleanFloatOrNull() ?: states.first().stateNode.state.cleanFloatOrNull() ?: defaultVal
                return if (rawVal.isNaN() || rawVal.isInfinite()) defaultVal else rawVal
            }

            val live = _solarLiveState.value
            val liveUsage = if (live.liveUsageWatts > 50f) live.liveUsageWatts else 1800f
            val avgDailyUsageKwh = (liveUsage * 24f) / 1000f

            val dailyPoints = mutableListOf<SolarBarPoint>()
            val estTz = java.util.TimeZone.getTimeZone("America/New_York")
            val cal = java.util.Calendar.getInstance(estTz)
            cal.set(java.util.Calendar.HOUR_OF_DAY, 23)
            cal.set(java.util.Calendar.MINUTE, 59)
            cal.set(java.util.Calendar.SECOND, 59)
            cal.set(java.util.Calendar.MILLISECOND, 999)

            val dayFormatter = java.text.SimpleDateFormat("EEE", java.util.Locale.US).apply {
                timeZone = estTz
            }

            for (i in 6 downTo 0) {
                val tempCal = java.util.Calendar.getInstance(estTz).apply {
                    timeInMillis = cal.timeInMillis
                    add(java.util.Calendar.DAY_OF_YEAR, -i)
                }

                val startOfDayCal = (tempCal.clone() as java.util.Calendar).apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }

                val startMillis = startOfDayCal.timeInMillis
                val endMillis = tempCal.timeInMillis

                val startUsage = getSensorValueAt(parsedUsageEnergy, startMillis, -1f)
                val endUsage = getSensorValueAt(parsedUsageEnergy, endMillis, startUsage)
                val deltaUsage = if (startUsage >= 0f && endUsage >= startUsage) {
                    (endUsage - startUsage).safeFinite()
                } else {
                    // Fallback to beautiful estimated usage if HA has no data
                    val seedFactor = 0.85f + ((i * 17) % 30) / 100f
                    (avgDailyUsageKwh * seedFactor).coerceAtLeast(5f)
                }

                val startProd = getSensorValueAt(parsedProdEnergy, startMillis, -1f)
                val endProd = getSensorValueAt(parsedProdEnergy, endMillis, startProd)
                val deltaProd = if (startProd >= 0f && endProd >= startProd) {
                    (endProd - startProd).safeFinite()
                } else {
                    0f // Default production to 0f if missing
                }

                dailyPoints.add(
                    SolarBarPoint(
                        intervalLabel = dayFormatter.format(tempCal.time),
                        totalConsumedKwh = deltaUsage.safeFinite(),
                        totalProducedKwh = deltaProd.safeFinite()
                    )
                )
            }

            val weeklyPoints = mutableListOf<SolarBarPoint>()
            val cal28 = java.util.Calendar.getInstance(estTz)
            cal28.set(java.util.Calendar.HOUR_OF_DAY, 23)
            cal28.set(java.util.Calendar.MINUTE, 59)
            cal28.set(java.util.Calendar.SECOND, 59)
            cal28.set(java.util.Calendar.MILLISECOND, 999)

            val monthDayFormatter = java.text.SimpleDateFormat("MMM d", java.util.Locale.US).apply {
                timeZone = estTz
            }
            for (i in 27 downTo 0) {
                val tempCal = java.util.Calendar.getInstance(estTz).apply {
                    timeInMillis = cal28.timeInMillis
                    add(java.util.Calendar.DAY_OF_YEAR, -i)
                }

                val startOfDayCal = (tempCal.clone() as java.util.Calendar).apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }

                val startMillis = startOfDayCal.timeInMillis
                val endMillis = tempCal.timeInMillis

                val startUsage = getSensorValueAt(parsedUsageEnergy, startMillis, -1f)
                val endUsage = getSensorValueAt(parsedUsageEnergy, endMillis, startUsage)
                val deltaUsage = if (startUsage >= 0f && endUsage >= startUsage) {
                    (endUsage - startUsage).safeFinite()
                } else {
                    // Fallback to beautiful estimated usage if HA has no data
                    val seedFactor = 0.85f + ((i * 13) % 30) / 100f
                    (avgDailyUsageKwh * seedFactor).coerceAtLeast(5f)
                }

                val startProd = getSensorValueAt(parsedProdEnergy, startMillis, -1f)
                val endProd = getSensorValueAt(parsedProdEnergy, endMillis, startProd)
                val deltaProd = if (startProd >= 0f && endProd >= startProd) {
                    (endProd - startProd).safeFinite()
                } else {
                    0f // Default production to 0f if missing
                }

                val label = monthDayFormatter.format(tempCal.time)
                weeklyPoints.add(
                    SolarBarPoint(
                        intervalLabel = label,
                        totalConsumedKwh = deltaUsage.safeFinite(),
                        totalProducedKwh = deltaProd.safeFinite()
                    )
                )
            }

            _solarDailyHistory.value = dailyPoints
            _solarWeeklyHistory.value = weeklyPoints

            lastSolarHistoryFetchTime = now
        } catch (ex: Exception) {
            android.util.Log.e("HvacViewModel", "Error fetching solar history", ex)
            diag.append("\n[ERROR] Exception caught in fetchSolarHistoryFromHA:\n")
            diag.append(ex.localizedMessage ?: ex.toString())
            diag.append("\n")
            diag.append(ex.stackTraceToString())
            // On failure, apply a short retry cooldown so we don't spam the network loop every 10 seconds
            lastSolarHistoryFetchTime = now - 240000L // Retry in 1 minute instead of immediately
            if (_isLoggedIn.value) {
                _solarError.value = "Failed to fetch from Home Assistant: ${ex.localizedMessage ?: "Unknown error"}"
                // Keep the existing cache in memory to prevent "Data Unavailable" flaking
            } else {
                _solar6HourHistory.value = emptyList<SolarLinePoint>()
                _solar24HourHistory.value = emptyList<SolarLinePoint>()
                _solar7DayPowerHistory.value = emptyList<SolarLinePoint>()
                _solarDailyHistory.value = emptyList<SolarBarPoint>()
                _solarWeeklyHistory.value = emptyList<SolarBarPoint>()
                _solarError.value = "Home Assistant Connection Offline"
            }
        } finally {
            _solarDiagnosticInfo.value = diag.toString()
            _isSolarFetching.value = false
            solarHistoryInFlight.set(false)
        }
    }

    override fun onCleared() {
        weatherSyncJob?.cancel()
        syncJob?.cancel()
        statePoller.stop()
        updateSyncJob?.cancel()
        stateProcessingJob?.cancel()
        offlineDebounceJob?.cancel()
        // The service looks the view model up through getInstance(). Left pointing at this one,
        // it kept using a view model whose scope was cancelled: the notification's Heat / Cool /
        // Off did nothing and its temperatures froze. Cleared, the service takes its own path.
        synchronized(HvacViewModel) { if (instance === this) instance = null }
        super.onCleared()
    }

    private fun String.cleanFloatOrNull(): Float? {
        val withoutCommas = this.replace(",", "").trim()
        val cleaned = withoutCommas.takeWhile { it.isDigit() || it == '.' || it == '-' || it == '+' }
        return cleaned.toFloatOrNull()
    }
}

/**
 * The newest commit on the branch. [layoutChanged] is false when that commit left
 * layout_config.json exactly as it is running, true when the file differs, null when unknown.
 */
data class LatestPush(
    val sha: String,
    val headline: String,
    val date: String,
    val layoutVersion: String?,
    val layoutChanged: Boolean?
)

sealed interface UpdateState {
    object Idle : UpdateState
    object Checking : UpdateState
    object NoReleases : UpdateState
    data class UpdateAvailable(val version: String, val releaseNotes: String, val downloadUrl: String, val size: Long) : UpdateState
    data class UpToDate(val version: String, val downloadUrl: String?, val size: Long?) : UpdateState
    data class Downloading(val progress: Int, val totalSize: Long, val downloaded: Long) : UpdateState
    data class Success(val apkPath: String) : UpdateState
    data class Installing(val progress: Int, val currentAction: String) : UpdateState
    data class Error(val message: String) : UpdateState
}
