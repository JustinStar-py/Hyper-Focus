package ir.night.guard

import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.service.notification.Condition
import android.service.notification.ZenPolicy
import android.util.Log

object MessageQuietMode {
    private const val TAG = "GuardPolicy"

    /**
     * [muteActive] is ProtectionSnapshot.muteMessagesActive: master on, global mute switch on, and
     * (lock hours, one-shot timer, or an active plan whose own mute switch is on). Nothing else is
     * re-checked here, so the decision lives in exactly one place.
     */
    fun reconcile(context: Context, store: GuardStore, muteActive: Boolean) {
        if (Build.VERSION.SDK_INT < 35) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.isNotificationPolicyAccessGranted) return

        val active = muteActive
        val storedId = store.messageRuleId
        val existingRule = storedId?.let { id -> runCatching { manager.getAutomaticZenRule(id) }.getOrNull() }
        val existing = if (existingRule != null && existingRule.isEnabled) storedId else null

        if (existing == null && !active) {
            if (storedId != null && existingRule == null) {
                store.messageRuleId = null
            }
            return
        }

        // H4: if mute is active and the stored rule no longer exists or was disabled, clear stale ID and re-add.
        if (existing == null && storedId != null) {
            Log.w(TAG, "Stored AutomaticZenRule $storedId missing/disabled while active; recreating")
            store.messageRuleId = null
        }

        val condition = Uri.parse("condition://" + context.packageName + "/focus-messages")
        val id = existing ?: manager.addAutomaticZenRule(
            AutomaticZenRule.Builder("هایپر فوکوس — اعلان پیام‌ها", condition)
                .setConfigurationActivity(ComponentName(context, MainActivity::class.java))
                .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                .setZenPolicy(
                    ZenPolicy.Builder().allowAllSounds()
                        .allowMessages(ZenPolicy.PEOPLE_TYPE_NONE)
                        .allowConversations(ZenPolicy.CONVERSATION_SENDERS_NONE)
                        .build()
                )
                .build()
        )

        // L2: null-check addAutomaticZenRule result before persisting or setting state.
        if (id.isNullOrBlank()) {
            Log.w(TAG, "addAutomaticZenRule returned null/blank; skipping state update")
            return
        }
        if (store.messageRuleId != id) {
            store.messageRuleId = id
        }
        manager.setAutomaticZenRuleState(
            id,
            Condition(condition, "هایپر فوکوس", if (active) Condition.STATE_TRUE else Condition.STATE_FALSE)
        )
        Log.d(TAG, "MessageQuietMode reconciled: active=$active ruleId=$id")
    }
}
