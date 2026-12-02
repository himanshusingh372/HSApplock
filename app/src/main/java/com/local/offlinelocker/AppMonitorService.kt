package com.local.offlinelocker

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityEvent

class AppMonitorService : AccessibilityService() {

    private lateinit var storage: LockStorage
    private var activeForegroundPkg: String? = null
    private var lastPromptedKey: String? = null
    private var lastPromptTimeMs: Long = 0L
    private var installerUnlockedUntilMs: Long = 0L
    private var wasInLockActivity: Boolean = false
    private var lastLockExitMs: Long = 0L
    private val exitCooldownByPkg = mutableMapOf<String, Long>()
    private var cachedLauncherPackages: Set<String> = emptySet()

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF || action == Intent.ACTION_USER_PRESENT) {
                if (::storage.isInitialized) {
                    storage.clearAllUnlockedApps()
                }
                activeForegroundPkg = null
                lastPromptedKey = null
                installerUnlockedUntilMs = 0L
                wasInLockActivity = false
                exitCooldownByPkg.clear()
            }
        }
    }

    companion object {
        private const val INSTALLER_GROUP_KEY = "APP_PACKAGE_INSTALLER_GROUP"

        private val SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.miui.securitycenter",
            "com.coloros.securityguard",
            "com.vivo.permissionmanager",
            "com.samsung.android.settings",
            "com.oneplus.security"
        )

        private val INSTALLER_PACKAGES = setOf(
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.coloros.packageinstaller",
            "com.oplus.apprecover"
        )

        private val TRANSIENT_OVERLAY_PACKAGES = setOf(
            "android",
            "com.android.intentresolver",
            "com.google.android.gms",
            "com.google.android.ext.services",
            "com.android.permissioncontroller",
            "com.miui.permcenter",
            "com.samsung.android.permissioncontroller",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.miui.inputmethod",
            "com.swiftkey.swiftkeyconfigurator",
            "com.touchtype.swiftkey"
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        storage = LockStorage(this)
        refreshLauncherPackages()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filter)
    }

    private fun refreshLauncherPackages() {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolvers = packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        cachedLauncherPackages = resolvers.mapNotNull { it.activityInfo?.packageName }.toSet()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }

        if (!::storage.isInitialized) {
            storage = LockStorage(this)
        }

        if (storage.isMasterPaused) {
            storage.clearAllUnlockedApps()
            activeForegroundPkg = null
            installerUnlockedUntilMs = 0L
            return
        }

        val rootPkg = rootInActiveWindow?.packageName?.toString()
        val eventPkg = event.packageName?.toString()
        val pkg = when {
            !rootPkg.isNullOrEmpty() -> rootPkg
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !eventPkg.isNullOrEmpty() -> eventPkg
            else -> return
        }

        val now = System.currentTimeMillis()

        // Track when our own LockActivity is on screen so its exit transition doesn't re-trigger
        if (pkg == packageName || pkg == "com.local.offlinelocker") {
            wasInLockActivity = true
            return
        }

        if (wasInLockActivity) {
            wasInLockActivity = false
            lastLockExitMs = now
        }

        // Ignore transient overlays and the 450ms window transition right after LockActivity closes
        if (TRANSIENT_OVERLAY_PACKAGES.contains(pkg) || (now - lastLockExitMs) < 450L) {
            return
        }

        val className = event.className?.toString().orEmpty()

        // Clear all active unlock sessions when Recents / Overview opens
        val isRecentsScreen = pkg == "com.android.systemui" &&
            (className.contains("Recents", ignoreCase = true) ||
                className.contains("Overview", ignoreCase = true) ||
                className.contains("TaskStack", ignoreCase = true))

        if (isRecentsScreen) {
            storage.clearAllUnlockedApps()
            activeForegroundPkg = null
            installerUnlockedUntilMs = 0L
            return
        }

        if (pkg == "com.android.systemui") return

        // Home Launcher returned to foreground
        if (cachedLauncherPackages.isEmpty()) refreshLauncherPackages()
        if (cachedLauncherPackages.contains(pkg)) {
            val prev = activeForegroundPkg
            if (prev != null && storage.isInstantLockEnabled) {
                storage.clearAppUnlocked(prev)
                exitCooldownByPkg[prev] = now

                if (SETTINGS_PACKAGES.contains(prev)) {
                    SETTINGS_PACKAGES.forEach {
                        storage.clearAppUnlocked(it)
                        exitCooldownByPkg[it] = now
                    }
                }
            }
            activeForegroundPkg = null
            return
        }

        // Switched between two distinct non-launcher apps
        val prev = activeForegroundPkg
        if (prev != null && prev != pkg && storage.isInstantLockEnabled) {
            val prevIsSettingsOrInstaller = SETTINGS_PACKAGES.contains(prev) || INSTALLER_PACKAGES.contains(prev)
            val currIsSettingsOrInstaller = SETTINGS_PACKAGES.contains(pkg) || INSTALLER_PACKAGES.contains(pkg)

            if (!(prevIsSettingsOrInstaller && currIsSettingsOrInstaller)) {
                storage.clearAppUnlocked(prev)
                exitCooldownByPkg[prev] = now
                // Opening any other regular app immediately ends the installer session
                if (!INSTALLER_PACKAGES.contains(pkg)) {
                    clearAllInstallerUnlocks(now)
                }
            }
        }
        activeForegroundPkg = pkg

        val lockedApps = storage.getLockedApps()

        // 1. Unified Package Installer check
        if (INSTALLER_PACKAGES.contains(pkg)) {
            val isAnyInstallerLocked = INSTALLER_PACKAGES.any { lockedApps.contains(it) }
            if (!isAnyInstallerLocked) return

            val isStoredUnlocked = storage.isAppUnlocked(INSTALLER_GROUP_KEY) ||
                INSTALLER_PACKAGES.any { storage.isAppUnlocked("APP_$it") }

            if (isStoredUnlocked) {
                // Start / extend the 8-second session window so multi-step dialogs never re-prompt
                if (now > installerUnlockedUntilMs) {
                    installerUnlockedUntilMs = now + 8000L
                }
                return
            }

            if (now < installerUnlockedUntilMs) {
                return
            }

            val isFakeCrash = INSTALLER_PACKAGES.any { storage.getFakeCrashApps().contains(it) }
            launchGuard(key = INSTALLER_GROUP_KEY, targetPackage = INSTALLER_GROUP_KEY, isFakeCrash = isFakeCrash)
            return
        }

        // 2. Standard Locked Apps & Settings check
        if (lockedApps.contains(pkg)) {
            val exitedAt = exitCooldownByPkg[pkg] ?: 0L
            if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                now - exitedAt < 1000L
            ) {
                return
            }

            val guardKey = "APP_$pkg"
            if (!storage.isAppUnlocked(guardKey)) {
                val isFakeCrash = storage.getFakeCrashApps().contains(pkg)
                launchGuard(key = guardKey, targetPackage = guardKey, isFakeCrash = isFakeCrash)
            }
        }
    }

    private fun clearAllInstallerUnlocks(now: Long) {
        installerUnlockedUntilMs = 0L
        storage.clearAppUnlocked(INSTALLER_GROUP_KEY)
        INSTALLER_PACKAGES.forEach {
            storage.clearAppUnlocked("APP_$it")
            exitCooldownByPkg[it] = now
        }
    }

    private fun launchGuard(key: String, targetPackage: String, isFakeCrash: Boolean) {
        val now = System.currentTimeMillis()
        if (key == lastPromptedKey && (now - lastPromptTimeMs) < 1200L) return
        lastPromptedKey = key
        lastPromptTimeMs = now

        val intent = Intent(this, LockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("TARGET_PACKAGE", targetPackage)
            putExtra("FAKE_CRASH", isFakeCrash)
        }
        startActivity(intent)
    }

    override fun onInterrupt() {
        // No-op
    }
}
