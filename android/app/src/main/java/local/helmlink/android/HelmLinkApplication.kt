package local.helmlink.android

import android.app.Application
import local.helmlink.android.ui.AppState

/**
 * Application singleton owning AppState so WebSocket signaling, Keystore vault,
 * and active MediaProjection sharing survive Activity configuration/recreation cleanly.
 */
class HelmLinkApplication : Application() {
    val appState: AppState by lazy { AppState(applicationContext) }
}
