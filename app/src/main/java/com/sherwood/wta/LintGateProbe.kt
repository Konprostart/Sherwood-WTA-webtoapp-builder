package com.sherwood.wta

/**
 * TEMPORARY probe for the lint gate. Deleted before commit.
 * `job` is provided by Koin/annotations; JobService is API 21 so this is not the issue.
 * `NotificationManager.createNotificationChannel` is API 26 while minSdk is 24, with no
 * guard, which is an unmistakable NewApi violation.
 */
internal object LintGateProbe {
    fun createChannel(manager: android.app.NotificationManager) {
        manager.createNotificationChannel(
            android.app.NotificationChannel("probe", "probe", 1)
        )
    }
}
