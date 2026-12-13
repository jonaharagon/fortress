package dev.jonaharagon.fortress.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import dev.jonaharagon.fortress.CompanionApp
import dev.jonaharagon.fortress.Hardening
import dev.jonaharagon.fortress.R

/**
 * The device-admin component that makes Fortress the *profile owner* of the work profile it creates.
 *
 * Fortress-locked must declare a [DeviceAdminReceiver] with this exact fully-qualified
 * class name and the same android.app.device_admin metadata, or installing it as an update
 * would break profile-owner continuity.
 */
class FortressDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            // Migrate old grants on upgrade, even if the user never opens Fortress again.
            Intent.ACTION_MY_PACKAGE_REPLACED -> CompanionApp.reconcile(context)
            // Android drops delegations on uninstall but the cross-profile list is name based.
            Intent.ACTION_PACKAGE_FULLY_REMOVED -> {
                if (intent.data?.schemeSpecificPart == CompanionApp.FREIGHTER.packageName(context)) {
                    CompanionApp.reconcile(context)
                }
            }
            else -> super.onReceive(context, intent)
        }
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        // Runs INSIDE the newly created work profile, where we are profile owner.
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = componentName(context)

        // Set the label first so the profile appears with its final name.
        dpm.setProfileName(admin, context.getString(R.string.profile_name))

        // ALLOW SIDELOADING IN THE WORK PROFILE.
        // My primary suggested workflow for users is to install everything inside the work profile
        // from an app store or browser inside the work profile. Users should always have this choice.
        val um = context.getSystemService(UserManager::class.java)
        val hadUnknownSourcesBlock = um?.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) == true
        Log.i(TAG, "DISALLOW_INSTALL_UNKNOWN_SOURCES present at provisioning = $hadUnknownSourcesBlock")
        // Capture whether sideloading was actually enabled: the call must not throw AND the restriction
        // must read back as gone. This gates profile-enable below. A profile enabled while the
        // restriction lingers is live but can't install Freighter or anything the user sideloads (the whole
        // point above!!), a silently half-provisioned state we must NOT ship.
        val unknownSourcesCleared = runCatching {
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        }.onFailure { Log.e(TAG, "failed to clear DISALLOW_INSTALL_UNKNOWN_SOURCES", it) }.isSuccess &&
            um?.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) == false

        // No optional companion is required to enable the profile. Keep the cross-profile
        // allowlist empty until the work copy can verify the installed Freighter certificate.
        if (unknownSourcesCleared) {
            Hardening.applyAll(context)
            dpm.setProfileEnabled(admin)
            Log.i(TAG, "Work profile provisioned and enabled.")
        } else {
            Log.e(TAG, "Cannot enable the profile while sideloading is blocked")
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(TAG, "Device admin enabled.")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.i(TAG, "Device admin disabled.")
    }

    companion object {
        private const val TAG = "Fortress"

        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, FortressDeviceAdminReceiver::class.java)
    }
}
