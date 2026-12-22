package dev.durandal.treni

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as App
        setContent { TreniTheme { Root(app.repo, app::syncNow) } }
    }

    override fun onResume() {
        super.onResume()
        (application as App).syncNow()
    }
}

private val Light = lightColorScheme(
    primary = Color(0xFF23527C), onPrimary = Color.White,
    primaryContainer = Color(0xFFD3E4F5), onPrimaryContainer = Color(0xFF0C2B45),
    secondaryContainer = Color(0xFFD3E4F5), onSecondaryContainer = Color(0xFF0C2B45),
    tertiary = Color(0xFF23703A), error = Color(0xFFB3261E),
    background = Color(0xFFF4F3EF), surface = Color(0xFFF4F3EF), onSurface = Color(0xFF1D2126),
    surfaceContainer = Color.White, surfaceContainerLow = Color.White, surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color.White, inversePrimary = Color(0xFF8DBBE4),
    onSurfaceVariant = Color(0xFF5C636B), outlineVariant = Color(0xFFDEDCD5),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF8DBBE4), onPrimary = Color(0xFF10202E),
    primaryContainer = Color(0xFF274A69), onPrimaryContainer = Color(0xFFD3E4F5),
    secondaryContainer = Color(0xFF274A69), onSecondaryContainer = Color(0xFFD3E4F5),
    tertiary = Color(0xFF86D39B), error = Color(0xFFFF9A8F),
    background = Color(0xFF15181C), surface = Color(0xFF15181C), onSurface = Color(0xFFE9E9E6),
    surfaceContainer = Color(0xFF1F2329), surfaceContainerLow = Color(0xFF1F2329),
    surfaceContainerHigh = Color(0xFF272C33),
    surfaceContainerHighest = Color(0xFF272C33), inversePrimary = Color(0xFF23527C),
    onSurfaceVariant = Color(0xFFA5ACB5), outlineVariant = Color(0xFF343A42),
)

@Composable
fun TreniTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light) {
        Surface(color = MaterialTheme.colorScheme.background, content = content)
    }
}

private const val PEOPLE = "people"
private const val TRAININGS = "trainings"
private const val SETTINGS = "settings"

/** Адрес экрана строкой: вкладка или «вкладка/id». */
@Composable
fun Root(repo: Repo, syncNow: () -> Unit) {
    val local by repo.state.collectAsStateWithLifecycle()
    val sync by repo.sync.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(PEOPLE) }
    val snackbar = remember { SnackbarHostState() }
    val tab = screen.substringBefore("/")
    val id = screen.substringAfter("/", "")

    BackHandler(enabled = screen != PEOPLE) { screen = if (id.isEmpty()) PEOPLE else tab }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            // На вложенных экранах место внизу занимает их кнопка
            if (id.isEmpty()) NavigationBar {
                listOf(
                    Triple(PEOPLE, "Люди", Icons.Default.Person),
                    Triple(TRAININGS, "Трени", Icons.Default.DateRange),
                    Triple(SETTINGS, "Настройки", Icons.Default.Settings),
                ).forEach { (key, label, icon) ->
                    NavigationBarItem(
                        selected = tab == key,
                        onClick = { screen = key },
                        icon = { Icon(icon, contentDescription = null) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding).imePadding()) {
            SyncBanner(local, sync, onClick = {
                if (local.connection == null) screen = SETTINGS else syncNow()
            })
            Box(Modifier.weight(1f)) {
                when {
                    tab == PEOPLE && id.isEmpty() ->
                        PeopleScreen(local.data, repo, open = { screen = "$PEOPLE/$it" })
                    tab == PEOPLE ->
                        PersonScreen(id, local.data, repo, snackbar, back = { screen = PEOPLE },
                            openTraining = { screen = "$TRAININGS/$it" })
                    tab == TRAININGS && id.isEmpty() ->
                        TrainingsScreen(local.data, repo, open = { screen = "$TRAININGS/$it" })
                    tab == TRAININGS ->
                        TrainingScreen(id, local.data, repo, back = { screen = TRAININGS })
                    else -> SettingsScreen(local, sync, repo, syncNow)
                }
            }
        }
    }
}

/** Молчит, когда всё хорошо. */
@Composable
private fun SyncBanner(local: Local, sync: SyncState, onClick: () -> Unit) {
    val text = when {
        local.connection == null -> "Таблица не подключена, данные только на этом телефоне"
        sync is SyncState.Failed && local.dirty.isNotEmpty() ->
            "${sync.message}. Не отправлено: ${local.dirty.size}. Повторить"
        sync is SyncState.Failed -> "${sync.message}. Повторить"
        else -> return
    }
    Surface(color = MaterialTheme.colorScheme.primaryContainer) {
        Text(
            text,
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
