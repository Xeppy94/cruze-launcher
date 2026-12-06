package hu.cruze.launcher

import android.service.notification.NotificationListenerService

/**
 * Üres értesítésfigyelő. Csak azért kell, mert a rendszer a többi app
 * MediaSession-jét ([android.media.session.MediaSessionManager.getActiveSessions])
 * csak engedélyezett értesítésfigyelővel rendelkező appnak adja ki.
 *
 * Engedélyezés ADB-vel:
 *   adb shell cmd notification allow_listener hu.cruze.launcher/hu.cruze.launcher.MediaListenerService
 */
class MediaListenerService : NotificationListenerService()
