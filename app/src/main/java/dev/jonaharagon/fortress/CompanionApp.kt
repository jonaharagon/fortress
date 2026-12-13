package dev.jonaharagon.fortress

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.util.Log
import dev.jonaharagon.fortress.admin.FortressDeviceAdminReceiver
import java.security.MessageDigest

// SHA-256 of the single current APK signing certificate. A key change requires an explicit pin update.
internal fun PackageInfo.signerDigest(): String? {
    val signer = signingInfo?.apkContentsSigners?.singleOrNull() ?: return null
    return MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).toHexString()
}

internal enum class CompanionApp(private val id: String, private val scope: String) {
    FREIGHTER("dev.jonaharagon.freighter", DevicePolicyManager.DELEGATION_ENABLE_SYSTEM_APP),
    FREEZER("dev.jonaharagon.freezer", DevicePolicyManager.DELEGATION_PACKAGE_ACCESS),
    FOREMAN("dev.jonaharagon.foreman", DevicePolicyManager.DELEGATION_APP_RESTRICTIONS);

    fun packageName(context: Context): String = if (context.packageName.endsWith(".debug")) "$id.debug" else id

    private fun verified(context: Context): Boolean {
        val pm = context.packageManager
        val name = packageName(context)
        return try {
            val info = pm.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
            val signer = info.signerDigest() ?: return false
            if (name == id) {
                signer == RELEASE_CERT
            } else {
                // Local debug builds normally share the developer's key. The checked-in debug
                // Freighter asset was signed separately. Never accept either key in release.
                (this == FREIGHTER && signer == BUNDLED_DEBUG_CERT) ||
                    pm.checkSignatures(context.packageName, name) == PackageManager.SIGNATURE_MATCH
            }
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot verify $name", e)
            false
        }
    }

    companion object {
        private const val TAG = "Fortress"
        // work-profiles/.github/workflows/android-release.yml, SIGNING_CERT_SHA256
        private const val RELEASE_CERT = "337184dcbacd1b90ebc3a77c511239cd423d9c6c88dcef51b12089c203c382d6"
        private const val BUNDLED_DEBUG_CERT = "d15a4e2c7761d49be9342c048b8b93bd4ed446c636c18678686f2001fd3fb11f"

        /** Recheck even existing grants. Older releases trusted package names alone. */
        fun reconcile(context: Context) {
            val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
            if (!dpm.isProfileOwnerApp(context.packageName)) return
            val admin = FortressDeviceAdminReceiver.componentName(context)
            for (app in entries) {
                val name = app.packageName(context)
                val trusted = app.verified(context)
                val scopes = if (trusted) listOf(app.scope) else emptyList()
                runCatching {
                    if (dpm.getDelegatedScopes(admin, name) != scopes) {
                        dpm.setDelegatedScopes(admin, name, scopes)
                    }
                }.onFailure { Log.e(TAG, "Cannot update delegation for $name", it) }

                if (app == FREIGHTER) {
                    // This list grants eligibility to ask for consent. Fortress manages just Freighter.
                    val allowed = if (trusted) setOf(name) else emptySet()
                    runCatching {
                        if (dpm.getCrossProfilePackages(admin) != allowed) {
                            dpm.setCrossProfilePackages(admin, allowed)
                        }
                    }.onFailure { Log.e(TAG, "Cannot update cross-profile packages", it) }
                }
            }
        }
    }
}
