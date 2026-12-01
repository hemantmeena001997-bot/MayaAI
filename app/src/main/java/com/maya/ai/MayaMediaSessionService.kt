package com.maya.ai

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Android grants access to active media sessions only after the user enables
 * MAYA in Notification Access settings. This service does not read message text.
 */
class MayaMediaSessionService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) = Unit
    override fun onNotificationRemoved(sbn: StatusBarNotification?) = Unit
}
