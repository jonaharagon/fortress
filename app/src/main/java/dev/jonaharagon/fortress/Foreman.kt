package dev.jonaharagon.fortress

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.util.Log
import dev.jonaharagon.fortress.admin.FortressDeviceAdminReceiver

/**
 * Delegation wiring for the OPTIONAL Foreman add-on.
 */
object Foreman {

    private const val TAG = "Fortress"

    private const val PACKAGE = "dev.jonaharagon.foreman"

    /** debug Fortress should use debug Foreman). */
    fun packageName(context: Context): String =
        if (context.packageName.endsWith(".debug")) "$PACKAGE.debug" else PACKAGE

    /**
     * Ensure Foreman holds the APP_RESTRICTIONS delegation in the WORK profile, so it can push managed
     * configuration there. No-op unless Fortress is the PROFILE OWNER of this user AND Foreman is installed.
     * Called from MainActivity.refresh() (every resume), so it self-heals once Foreman is
     * Ferried in without a reinstall. Idempotent: skips the call when the scope is held, to avoid a
     * redundant DELEGATION_CHANGED broadcast.
     */
    fun ensureAppRestrictionsDelegation(context: Context) {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isProfileOwnerApp(context.packageName)) return
        val foremanPkg = packageName(context)
        // setDelegatedScopes throws if the delegate isn't installed for this user. guard explicitly.
        val installed = runCatching { context.packageManager.getPackageInfo(foremanPkg, 0); true }
            .getOrDefault(false)
        if (!installed) return
        val admin = FortressDeviceAdminReceiver.componentName(context)
        val alreadyHeld = runCatching {
            dpm.getDelegatedScopes(admin, foremanPkg)
                .contains(DevicePolicyManager.DELEGATION_APP_RESTRICTIONS)
        }.getOrDefault(false)
        if (alreadyHeld) return
        runCatching {
            dpm.setDelegatedScopes(
                admin, foremanPkg, listOf(DevicePolicyManager.DELEGATION_APP_RESTRICTIONS),
            )
            Log.i(TAG, "Delegated APP_RESTRICTIONS to Foreman: $foremanPkg")
        }.onFailure { Log.e(TAG, "failed to delegate APP_RESTRICTIONS to Foreman", it) }
    }
}
