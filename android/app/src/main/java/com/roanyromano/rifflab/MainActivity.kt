package com.roanyromano.rifflab

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import com.roanyromano.rifflab.ui.AppViewModel
import com.roanyromano.rifflab.ui.RiffLabApp
import com.roanyromano.rifflab.ui.theme.RiffLabTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleShare(intent)
        setContent { RiffLabTheme { RiffLabApp(vm) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** "Condividi" da YouTube (link testuale) o da un file manager (audio). */
    private fun handleShare(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    stream != null -> vm.submitUri(stream)
                    text != null -> vm.submitUrl(text)
                }
            }
            Intent.ACTION_VIEW -> intent.data?.let { vm.submitUri(it) }
        }
    }
}
