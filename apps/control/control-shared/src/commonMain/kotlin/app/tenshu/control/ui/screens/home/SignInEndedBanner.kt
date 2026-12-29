package app.tenshu.control.ui.screens.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tenshu.control.shared.resources.Res
import app.tenshu.control.shared.resources.home_sign_in_ended_body
import app.tenshu.control.shared.resources.home_sign_in_ended_dismiss
import app.tenshu.control.shared.resources.home_sign_in_ended_sign_in
import app.tenshu.control.shared.resources.home_sign_in_ended_title
import org.jetbrains.compose.resources.stringResource

/**
 * The "sign in again" home banner over [SignInEndedViewModel]. Pure UI: the consumer wires [onSignIn]
 * to the sign-in screen, and the banner goes by itself once the user is signed in.
 */
@Composable
fun SignInEndedBanner(
    viewModel: SignInEndedViewModel,
    onSignIn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    AnimatedVisibility(visible = state.visible, modifier = modifier) {
        SignInEndedContent(email = state.email, onSignIn = onSignIn, onDismiss = viewModel::onDismiss)
    }
}

@Composable
internal fun SignInEndedContent(
    email: String,
    onSignIn: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
        ) {
            Text(
                text = stringResource(Res.string.home_sign_in_ended_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(Res.string.home_sign_in_ended_body, email),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(Res.string.home_sign_in_ended_dismiss))
                }
                Button(onClick = onSignIn) {
                    Text(stringResource(Res.string.home_sign_in_ended_sign_in))
                }
            }
        }
    }
}
