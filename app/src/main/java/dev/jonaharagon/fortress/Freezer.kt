package dev.jonaharagon.fortress

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.util.Log
import dev.jonaharagon.fortress.admin.FortressDeviceAdminReceiver

/** Delegation wiring for the OPTIONAL Freezer add-on. */
object Freezer {

    private const val TAG = "Fortress"

    private const val PACKAGE = "dev.jonaharagon.freezer"

    /** debug Fortress should use debug Freezer */
    fun packageName(context: Context): String =
        if (context.packageName.endsWith(".debug")) "$PACKAGE.debug" else PACKAGE

    /**
     * Ensure Freezer holds the PACKAGE_ACCESS delegation in the WORK profile, so it can suspend/hide
     * apps there. No-op unless Fortress is the PROFILE OWNER of this user AND Freezer is installed.
     * Idempotent: skips the call when the scope is held, to avoid a redundant DELEGATION_CHANGED broadcast.
     *
     * Fortress-locked needs to revoke this.
     * NOTE: revoking does NOT un-suspend/un-hide apps Freezer already acted on.
     * In fact, hide/suspend will be irreversible in that case, note in README :)
     */
    fun ensurePackageAccessDelegation(context: Context) {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isProfileOwnerApp(context.packageName)) return
        val freezerPkg = packageName(context)
        // setDelegatedScopes throws if the delegate isn't installed for this user: guard explicitly.
        val installed = runCatching { context.packageManager.getPackageInfo(freezerPkg, 0); true }
            .getOrDefault(false)
        if (!installed) return
        val admin = FortressDeviceAdminReceiver.componentName(context)
        val alreadyHeld = runCatching {
            dpm.getDelegatedScopes(admin, freezerPkg)
                .contains(DevicePolicyManager.DELEGATION_PACKAGE_ACCESS)
        }.getOrDefault(false)
        if (alreadyHeld) return
        runCatching {
            dpm.setDelegatedScopes(
                admin, freezerPkg, listOf(DevicePolicyManager.DELEGATION_PACKAGE_ACCESS),
            )
            Log.i(TAG, "Delegated PACKAGE_ACCESS to Freezer: $freezerPkg")
        }.onFailure { Log.e(TAG, "failed to delegate PACKAGE_ACCESS to Freezer", it) }
    }
}
