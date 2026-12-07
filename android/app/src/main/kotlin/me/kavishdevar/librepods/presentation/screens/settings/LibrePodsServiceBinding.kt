package me.kavishdevar.librepods.presentation.screens.settings

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import me.kavishdevar.librepods.services.LibrePodsService

@Composable
internal fun rememberLibrePodsService(): LibrePodsService? {
    val context = LocalContext.current
    var service by remember { mutableStateOf<LibrePodsService?>(null) }
    DisposableEffect(context) {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = (binder as? LibrePodsService.LocalBinder)?.getService()
            }
            override fun onServiceDisconnected(name: ComponentName?) { service = null }
        }
        val bound = runCatching { context.bindService(Intent(context, LibrePodsService::class.java), connection, 0) }.getOrDefault(false)
        onDispose { if (bound) context.unbindService(connection) }
    }
    return service
}
