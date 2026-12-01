package com.philbert.watchlink

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.philbert.watchlink.ui.LinkScreen
import com.philbert.watchlink.ui.WatchLinkTheme

class LinkActivity : ComponentActivity() {
    private val runtime by lazy { (application as WatchLinkApp).runtime }
    private var error by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WatchLinkTheme {
                LinkScreen(
                    error = error,
                    onQr = { accept(runtime.controller.linkFromQr(it)) },
                    onManual = { accept(runtime.controller.linkFromManual(it)) },
                    onBack = { finish() },
                )
            }
        }
    }

    private fun accept(problem: String?) {
        if (problem != null) {
            error = problem
            return
        }
        runtime.ensureService()
        finish()
    }
}
