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
                exitCooldownByPkg.clear()
            }
        }
    }

    companion object {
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

        // System dialogs, autofill/password managers, share sheets, keyboards, and permission popups
        // that appear INSIDE an open app without the user leaving that app
        private val TRANSIENT_OVERLAY_PACKAGES = setOf(
            "android",
            "com.android.intentresolver",
            "com.google.android.gms",
            "com.google.android.ext.services",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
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
            return
        }

        // Only trust rootInActiveWindow when available; ignore null/transient transition windows
        val rootPkg = rootInActiveWindow?.packageName?.toString()
        val eventPkg = event.packageName?.toString()
        val pkg = when {
            !rootPkg.isNullOrEmpty() -> rootPkg
            eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !eventPkg.isNullOrEmpty() -> eventPkg
            else -> return
        }

        if (pkg == packageName || pkg == "com.local.offlinelocker" || TRANSIENT_OVERLAY_PACKAGES.contains(pkg)) {
            return
        }

        val className = event.className?.toString().orEmpty()

        // Clear all active unlock sessions immediately when Recents / Overview opens
        val isRecentsScreen = pkg == "com.android.systemui" &&
            (className.contains("Recents", ignoreCase = true) ||
                className.contains("Overview", ignoreCase = true) ||
                className.contains("TaskStack", ignoreCase = true))

        if (isRecentsScreen) {
            storage.clearAllUnlockedApps()
            activeForegroundPkg = null
            return
        }

        // Ignore SystemUI status bar / notification shade / volume / toast overlays
        if (pkg == "com.android.systemui") return

        // If the user returned to the Home Launcher, clear the previously active app's session
        if (cachedLauncherPackages.isEmpty()) refreshLauncherPackages()
        if (cachedLauncherPackages.contains(pkg)) {
            val prev = activeForegroundPkg
            if (prev != null && storage.isInstantLockEnabled) {
                storage.clearAppUnlocked(prev)
                exitCooldownByPkg[prev] = System.currentTimeMillis()
                if (SETTINGS_PACKAGES.contains(prev) || INSTALLER_PACKAGES.contains(prev)) {
                    SETTINGS_PACKAGES.forEach {
                        storage.clearAppUnlocked(it)
                        exitCooldownByPkg[it] = System.currentTimeMillis()
                    }
                    INSTALLER_PACKAGES.forEach {
                        storage.clearAppUnlocked(it)
                        exitCooldownByPkg[it] = System.currentTimeMillis()
                    }
                }
            }
            activeForegroundPkg = null
            return
        }

        // Switched between two distinct real apps
        val prev = activeForegroundPkg
        if (prev != null && prev != pkg) {
            if (storage.isInstantLockEnabled) {
                val prevIsSettingsGroup = SETTINGS_PACKAGES.contains(prev) || INSTALLER_PACKAGES.contains(prev)
                val currIsSettingsGroup = SETTINGS_PACKAGES.contains(pkg) || INSTALLER_PACKAGES.contains(pkg)

                if (!(prevIsSettingsGroup && currIsSettingsGroup)) {
                    storage.clearAppUnlocked(prev)
                    exitCooldownByPkg[prev] = System.currentTimeMillis()
                }
            }
        }
        activeForegroundPkg = pkg

        val lockedApps = storage.getLockedApps()
        if (lockedApps.contains(pkg)) {
            val exitedAt = exitCooldownByPkg[pkg] ?: 0L
            if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                System.currentTimeMillis() - exitedAt < 900L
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

    private fun launchGuard(key: String, targetPackage: String, isFakeCrash: Boolean) {
        val now = System.currentTimeMillis()
        if (key == lastPromptedKey && (now - lastPromptTimeMs) < 900L) return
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
