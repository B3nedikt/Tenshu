package app.tenshu.calendar.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.tenshu.calendar.shared.resources.Res
import app.tenshu.calendar.shared.resources.calendar_settings
import app.tenshu.ui.chrome.AppTopAppBar
import app.tenshu.ui.legal.AppPrivacyPolicyListItem
import app.tenshu.ui.legal.OpenSourceLicencesListItem
import org.jetbrains.compose.resources.stringResource

/**
 * Calendar's settings, reached from the cogwheel on the home screen.
 *
 * ⚠ Holds the in-app privacy policy (App Store 5.1.1(i), Play User Data policy) and the open-source
 * notices (`docs/oss-licences.md`). Removing either breaks a store or licence obligation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CalendarSettingsScreen(
    onBack: () -> Unit,
    onOpenLicences: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = { AppTopAppBar(title = stringResource(Res.string.calendar_settings), onBack = onBack) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            AppPrivacyPolicyListItem()
            OpenSourceLicencesListItem(onClick = onOpenLicences)
        }
    }
}
