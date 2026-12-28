package app.tenshu.mail.android

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import app.tenshu.mail.ui.AndroidMailFiles
import app.tenshu.mail.ui.App
import app.tenshu.mail.ui.MailSurface
import app.tenshu.ui.theme.TenshuTheme
import org.koin.android.ext.android.get

// Mail Android entry point. ComponentActivity provides the ViewModelStore / SavedState / Lifecycle
// owners for free, so the shell is TenshuTheme { App() }.
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ⚠ Before `setContent`: the file pickers are activity results, registered while the
        // activity is being created (`AndroidMailFiles`).
        get<AndroidMailFiles>().attach(this)
        enableEdgeToEdge()
        setContent {
            TenshuTheme {
                // The surface runs under the system bars; the app keeps clear of them and of the
                // keyboard, which the composer's fields would otherwise sit behind.
                MailSurface {
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        App()
                    }
                }
            }
        }
    }

    /**
     * The manifest keeps the activity across a dark-mode switch (`uiMode`), so the system-bar icons
     * are chosen again here for the new mode. Compose reads the new configuration on its own.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }
}
