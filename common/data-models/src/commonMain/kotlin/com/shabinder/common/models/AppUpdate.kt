package com.shabinder.common.models

/**
 * FlyerPlus self-update. Each push to main is built by GitHub Actions and published as a
 * GitHub Release tagged "build-N", where N is the Actions run number and also the app's versionCode.
 * The Android app checks those releases (Settings → App updates) and installs newer builds.
 */
const val APP_UPDATE_ACTION = "flyerplus.app.update"

object AppUpdateInfo {
    /** Set by platforms that can update themselves (Android). The settings row is hidden elsewhere. */
    var supported: Boolean = false

    /** Build number of the installed app (its versionCode). */
    var installedBuild: Int = 0
}
