package dev.jonaharagon.fortress

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.util.Log
import dev.jonaharagon.fortress.admin.FortressDeviceAdminReceiver

/** Delegation wiring for the OPTIONAL Freighter add-on. */
object Freighter {

    private const val TAG = "Fortress"

    /**
     * Bundled Freighter APK asset filename. Debug: committed at `src/debug/assets/freighter.apk`. Release:
     * built + bundled into `src/release/assets/` by CI (gitignored).
     */
    const val ASSET = "freighter.apk"

    private const val PACKAGE = "dev.jonaharagon.freighter"

    // When this app is a debug build then we will install the debug version of Freighter too
    fun packageName(context: Context): String =
        if (context.packageName.endsWith(".debug")) "$PACKAGE.debug" else PACKAGE

    /**
     * Ensure Freighter holds the ENABLE_SYSTEM_APP delegation in the WORK profile, so it can enable curated
     * system apps (e.g. Vanadium) into it (Freighter's "Enable system apps" picker).
     *
     * No-op unless Fortress is the PROFILE OWNER of this user AND Freighter is installed.
     * Called from MainActivity.refresh() (every resume), so it self-heals once Freighter is installed
     * without needing a reinstall. Idempotent: skips the call when the scope is held,
     * to avoid a redundant DELEGATION_CHANGED broadcast.
     *
     * Fortress-lockdown needs to revoke this or Freighter will retain this permission.
     */
    fun ensureSystemAppDelegation(context: Context) {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isProfileOwnerApp(context.packageName)) return
        val freighterPkg = packageName(context)
        // setDelegatedScopes throws if the delegate isn't installed for this user, guard explicitly here.
        val installed = runCatching { context.packageManager.getPackageInfo(freighterPkg, 0); true }
            .getOrDefault(false)
        if (!installed) return
        val admin = FortressDeviceAdminReceiver.componentName(context)
        val alreadyHeld = runCatching {
            dpm.getDelegatedScopes(admin, freighterPkg)
                .contains(DevicePolicyManager.DELEGATION_ENABLE_SYSTEM_APP)
        }.getOrDefault(false)
        if (alreadyHeld) return
        runCatching {
            dpm.setDelegatedScopes(
                admin, freighterPkg, listOf(DevicePolicyManager.DELEGATION_ENABLE_SYSTEM_APP),
            )
            Log.i(TAG, "Delegated ENABLE_SYSTEM_APP to Freighter: $freighterPkg")
        }.onFailure { Log.e(TAG, "failed to delegate ENABLE_SYSTEM_APP to Freighter", it) }
    }

    /** Lowercase hex (used for the per-install random status-broadcast action suffix). */
    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02x".format(b.toInt() and 0xFF))
        return sb.toString()
    }
}
