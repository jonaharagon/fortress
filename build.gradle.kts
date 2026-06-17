// Root build file for the Fortress "setup" app.
// Fortress is deliberately framework-only (no AndroidX / no third-party runtime
// dependencies) so a security-conscious user can audit the entire app. Do not add
// libraries without recording why in THREAT_MODEL.md.
plugins {
    alias(libs.plugins.android.application) apply false
}
