package com.stash.core.media.tidal

import android.service.notification.NotificationListenerService

/**
 * What the user turns on under notification access, which is how Android lets one app control another's player
 * ([android.media.session.MediaSessionManager.getActiveSessions]). It does nothing: the manifest turns every kind of
 * notification off for it (Android 12+), and it reads none on older versions.
 */
class TidalAccessService : NotificationListenerService()
