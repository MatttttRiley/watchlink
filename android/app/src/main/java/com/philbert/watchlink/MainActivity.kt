package com.philbert.watchlink

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.philbert.watchlink.protocol.WatchNotification
import com.philbert.watchlink.ui.MainScreen
import com.philbert.watchlink.ui.WatchLinkTheme
import java.util.UUID

class MainActivity : ComponentActivity() {
    private val runtime by lazy { (application as WatchLinkApp).runtime }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        runtime.ensureService()
        runtime.controller.retryConnection()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state by runtime.controller.state.collectAsState()
            WatchLinkTheme {
                MainScreen(
                    state = state,
                    onSendTest = { runtime.sender.submit(testNotification()) },
                    onLink = { startActivity(Intent(this, LinkActivity::class.java)) },
                    onNotificationAccess = {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    },
                    onFindWatch = { runtime.controller.sendFindWatch() },
                    onRetry = {
                        runtime.ensureService()
                        runtime.controller.retryConnection()
                    },
                    onUnlink = { runtime.controller.unlink() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runtime.controller.refreshNotificationAccess()
        requestNeededPermissions()
        if (runtime.store.load() != null) runtime.ensureService()
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            needed += Manifest.permission.BLUETOOTH_SCAN
            needed += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    private fun testNotification(): WatchNotification {
        return WatchNotification(
            id = "test-" + UUID.randomUUID().toString(),
            appPackage = packageName,
            appName = "WatchLink",
            title = "Test",
            body = "Hello from WatchLink",
            timestampMillis = System.currentTimeMillis(),
            category = "other",
        )
    }
}
