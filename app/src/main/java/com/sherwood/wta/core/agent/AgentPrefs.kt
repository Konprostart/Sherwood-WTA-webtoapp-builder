package com.sherwood.wta.core.agent

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.sherwood.wta.core.agent.permission.AgentApprovalMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val Context.agentPrefsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "aicoding_prefs"
)

class AgentPrefs(private val context: Context) {

    /** Legacy two-state preference, still written so older builds keep working. */
    val autoApproveFlow: Flow<Boolean> = context.agentPrefsDataStore.data.map { prefs ->
        prefs[KEY_AUTO_APPROVE] ?: false
    }

    /**
     * The selected approval level.
     *
     * Migration from the legacy boolean happens on read: a stored
     * [KEY_APPROVAL_MODE] always wins; otherwise `auto_approve = true` maps to
     * [AgentApprovalMode.FULL_AUTO] and `false` (or absent) maps to the default
     * [AgentApprovalMode.CONFIRM_RISKY]. The stricter levels were never reachable before,
     * so inferring them would silently take autonomy away from an existing user.
     */
    val approvalModeFlow: Flow<AgentApprovalMode> = context.agentPrefsDataStore.data
        .map { prefs -> resolveApprovalMode(prefs) }
        .distinctUntilChanged()

    /** Persists the level and keeps the legacy boolean in sync for downgrade safety. */
    suspend fun setApprovalMode(mode: AgentApprovalMode) {
        context.agentPrefsDataStore.edit { prefs ->
            prefs[KEY_APPROVAL_MODE] = mode.name
            prefs[KEY_AUTO_APPROVE] = mode.skipsPrompt
        }
    }

    suspend fun setAutoApprove(enabled: Boolean) {
        setApprovalMode(
            if (enabled) AgentApprovalMode.FULL_AUTO else AgentApprovalMode.DEFAULT
        )
    }

    companion object {
        private val KEY_AUTO_APPROVE = booleanPreferencesKey("auto_approve")
        private val KEY_APPROVAL_MODE = stringPreferencesKey("agent_approval_mode")

        /**
         * Pure resolution of the stored approval level, shared by the Flow above and by
         * [AgentPrefsApprovalModeTest] so migration is testable without DataStore.
         */
        fun resolveApprovalMode(
            storedName: String?,
            legacyAutoApprove: Boolean?
        ): AgentApprovalMode {
            AgentApprovalMode.fromNameOrNull(storedName)?.let { return it }
            return if (legacyAutoApprove == true) {
                AgentApprovalMode.FULL_AUTO
            } else {
                AgentApprovalMode.DEFAULT
            }
        }

        private fun resolveApprovalMode(prefs: Preferences): AgentApprovalMode =
            resolveApprovalMode(
                storedName = prefs[KEY_APPROVAL_MODE],
                legacyAutoApprove = prefs[KEY_AUTO_APPROVE]
            )
    }
}
