package com.pcl.app

/** How the Remote announces a call, following its own ringer switch like any phone. */
internal object RemoteAlertPolicy {
    // AudioManager.RINGER_MODE_* values, kept here so the policy runs without Android.
    const val SILENT = 0
    const val VIBRATE = 1
    const val NORMAL = 2

    fun rings(ringerMode: Int): Boolean = ringerMode == NORMAL
    fun vibrates(ringerMode: Int): Boolean = ringerMode != SILENT
}

/** Ties a number PCL asked the Gateway to dial to the call that follows, and to no later one. */
internal object GatewayDialCarryover {
    const val WINDOW_MS = 20_000L

    fun belongsToNewCall(dialedAtMs: Long, nowMs: Long): Boolean =
        dialedAtMs > 0L && nowMs - dialedAtMs in 0L..WINDOW_MS
}

/** What to do after Android's permission dialog closed. */
internal object PermissionOutcome {
    enum class Next { CONTINUE, ASK_AGAIN, OPEN_SETTINGS }

    /**
     * [canAskAgain] is Android's shouldShowRequestPermissionRationale for each refused permission:
     * false after an answer means Android will not show the dialog any more.
     */
    fun next(answered: Boolean, refused: List<Boolean>): Next = when {
        !answered -> Next.ASK_AGAIN
        refused.isEmpty() -> Next.CONTINUE
        refused.any { canAskAgain -> !canAskAgain } -> Next.OPEN_SETTINGS
        else -> Next.ASK_AGAIN
    }
}
