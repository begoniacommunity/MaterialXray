package com.material.xray

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.serialization.NavKeySerializer
import com.material.xray.core.android.locale.notifyAppLocaleChanged
import com.material.xray.core.common.di.ApplicationScope
import com.material.xray.core.navigation.DetailKey
import com.material.xray.core.runtime.SettingsRuntimeManager
import com.material.xray.core.ui.theme.MaterialXrayTheme
import com.material.xray.feature.settings.SettingsDataState
import com.material.xray.navigation.DetailKeyContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.koin.android.ext.android.inject
import org.koin.core.qualifier.named

/**
 * Hosts nested detail subpages on phone-sized windows as a real Android Activity, so open, close,
 * and predictive Back animations come directly from the platform and OEM WindowManager.
 */
class DetailActivity : AppCompatActivity() {

    private val settingsDataState: SettingsDataState by inject()
    private val settingsRuntimeManager: SettingsRuntimeManager by inject()
    private val appScope: CoroutineScope by inject(named<ApplicationScope>())
    private var detailKey by mutableStateOf<DetailKey?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialKey = decodeDetailKey(intent.getStringExtra(EXTRA_DETAIL_KEY))
        if (initialKey == null) {
            finish()
            return
        }
        detailKey = initialKey
        notifyAppLocaleChanged()
        val navigationBarStyle = if (
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        ) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(navigationBarStyle = navigationBarStyle)
        setContent {
            MaterialXrayTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val activeKey = detailKey ?: return@Surface
                    val settings by settingsDataState.data.collectAsStateWithLifecycle()
                    val loadedSettings = settings ?: return@Surface
                    DetailKeyContent(
                        key = activeKey,
                        settings = loadedSettings,
                        onBack = ::finish,
                        onXrayCoreDisposed = {
                            appScope.launch { settingsRuntimeManager.refreshXrayCoreVersion() }
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val newKey = decodeDetailKey(intent.getStringExtra(EXTRA_DETAIL_KEY)) ?: return
        setIntent(intent)
        detailKey = newKey
    }

    companion object {
        private const val EXTRA_DETAIL_KEY = "com.material.xray.extra.DETAIL_KEY"
        private val detailKeySerializer = NavKeySerializer<DetailKey>()

        fun createIntent(context: Context, key: DetailKey): Intent = Intent(context, DetailActivity::class.java)
            .putExtra(EXTRA_DETAIL_KEY, encodeDetailKey(key))

        internal fun encodeDetailKey(key: DetailKey): String = Json.encodeToString(detailKeySerializer, key)

        internal fun decodeDetailKey(encoded: String?): DetailKey? = encoded?.let {
            runCatching { Json.decodeFromString(detailKeySerializer, it) }.getOrNull()
        }
    }
}
