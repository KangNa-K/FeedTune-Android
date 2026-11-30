package cc.feedtune.android

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import cc.feedtune.android.core.DownloadActions
import cc.feedtune.android.core.Episode
import cc.feedtune.android.ui.FeedTuneApp

class MainActivity : ComponentActivity() {
    private val notificationTarget = androidx.compose.runtime.mutableStateOf<cc.feedtune.android.automation.NotificationRoute.Target?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        notificationTarget.value = cc.feedtune.android.automation.NotificationRoute.read(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as FeedTuneApplication
        notificationTarget.value = cc.feedtune.android.automation.NotificationRoute.read(intent)
        setContent {
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
            val downloads = remember {
                object : DownloadActions by app.downloads {
                    override fun download(episode: Episode) {
                        if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        app.downloads.download(episode)
                    }
                }
            }
            FeedTuneApp(app.repository, app.playback, downloads, app.transfers,
                notificationTarget = notificationTarget.value,
                onNotificationConsumed = { notificationTarget.value = null })
        }
    }
}
