package app.tenshu.control.ui.screens.newuser

import app.tenshu.ui.layout.AppScrollingPage
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.tenshu.control.data.CommerceProducts
import app.tenshu.control.ui.screens.services.AccountPlanCards
import app.tenshu.control.shared.resources.new_user_account_title
import app.tenshu.control.shared.resources.new_user_account_body
import app.tenshu.control.shared.resources.new_user_account_cta
import app.tenshu.control.shared.resources.new_user_plan_continue_with
import app.tenshu.control.shared.resources.account_picker_basic_price
import app.tenshu.control.shared.resources.account_picker_free_title
import app.tenshu.control.shared.resources.account_picker_basic_title
import app.tenshu.control.shared.resources.account_picker_premium_title
import androidx.compose.material3.OutlinedButton
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tenshu.control.data.BiometricPromptCopy
import app.tenshu.control.data.rememberBiometricPromptHost
import app.tenshu.control.shared.resources.Res
import app.tenshu.control.shared.resources.biometric_prompt_setup_negative
import app.tenshu.control.shared.resources.biometric_prompt_setup_subtitle
import app.tenshu.control.shared.resources.biometric_prompt_setup_title
import app.tenshu.control.shared.resources.device_protection_back
import app.tenshu.control.shared.resources.error_passphrase_too_short
import app.tenshu.control.shared.resources.error_passphrases_do_not_match
import app.tenshu.control.shared.resources.new_user_continue
import app.tenshu.control.shared.resources.new_user_error_biometric_enroll_failed
import app.tenshu.control.shared.resources.new_user_error_biometric_finalize_failed
import app.tenshu.control.shared.resources.new_user_error_local_unlock_setup_failed
import app.tenshu.control.shared.resources.new_user_error_realm_bootstrap_failed
import app.tenshu.control.shared.resources.new_user_registering
import app.tenshu.control.shared.resources.account_picker_have_code
import app.tenshu.control.shared.resources.new_user_plan_body
import app.tenshu.control.shared.resources.new_user_plan_not_now
import app.tenshu.control.shared.resources.new_user_plan_skip_caption
import app.tenshu.control.shared.resources.new_user_plan_title
import app.tenshu.control.shared.resources.new_user_youre_set_up
import app.tenshu.control.shared.resources.new_user_youre_set_up_body
import app.tenshu.control.shared.resources.new_user_youre_set_up_signed_in_body
import app.tenshu.control.ui.screens.unlock.DeviceProtectionStep
import app.tenshu.control.ui.screens.unlock.rememberDeviceKeyStorage
import app.tenshu.control.ui.screens.unlock.SetupUnlockStep
import app.tenshu.ui.components.marks.MarkOutline
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel

/**
 * New-user flow per `docs/proposals/onboarding-low-friction.md` §4. The
 * recovery-phrase ceremony is no longer in the first-run path — phrase
 * generation is silent, and capture is deferred to Settings (§7.4).
 *
 * Screens in order:
 *  - `SetupUnlock` (§4.1): passphrase entry. Phrase is minted lazily on
 *    submit; never shown.
 *  - `Bootstrapping`: invisible spinner while `createRealm` + the
 *    passphrase-wrapping run.
 *  - `ChoosePlan`: the account first, then the plans that account may buy. Skippable: local-first
 *    (ADR 0019) means finishing without an account is a legitimate choice.
 *  - `YoureSetUp` (§4.2): "You're set up" terminal page with a single
 *    Continue CTA into Control's home surface.
 *
 * The single exit callback [onOpenDrive] lands on Home. The screen routes
 * via [exitTo] in the UI state; back-navigation out of the first-run flow is
 * handled by the nav host (hardware/gesture back).
 *
 * [onSignIn], [onSubscribe] and [onHaveCode] leave the plan step for a screen pushed over this
 * one. Coming back signed in shows the plans; coming back with a plan bought or redeemed, "You're set up".
 */
@Composable
fun NewUserScreen(
    onOpenDrive: () -> Unit,
    onSignIn: () -> Unit,
    onSubscribe: (productId: String) -> Unit,
    onHaveCode: () -> Unit,
) {
    val viewModel = koinViewModel<NewUserViewModel>()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val promptHost = rememberBiometricPromptHost()
    val keyStorage = rememberDeviceKeyStorage()
    val promptCopy = BiometricPromptCopy(
        title = stringResource(Res.string.biometric_prompt_setup_title),
        subtitle = stringResource(Res.string.biometric_prompt_setup_subtitle),
        negativeButton = stringResource(Res.string.biometric_prompt_setup_negative),
    )

    LaunchedEffect(state.step, state.exitTo) {
        if (state.step != NewUserStep.Done) return@LaunchedEffect
        when (state.exitTo) {
            NewUserExit.OpenDrive -> onOpenDrive()
            null -> Unit
        }
    }

    AppScrollingPage(maxWidth = 560.dp) {
        when (state.step) {
            NewUserStep.SetupUnlock -> if (!state.advancedUnlock) {
                // Device-protection default (control-keep-device-unlocked.md §4.1):
                // headless realm creation, no passphrase floor.
                DeviceProtectionStep(
                    busy = state.unlockSetupBusy,
                    error = state.error?.label(),
                    onContinue = viewModel::onUseDeviceProtection,
                    onAddLock = viewModel::onShowAdvancedUnlock,
                    keyStorage = keyStorage,
                )
            } else {
                // Expert opt-in — the old forced floor, now optional.
                SetupUnlockStep(
                    passphrase = state.unlockPassphrase,
                    confirm = state.unlockPassphraseConfirm,
                    busy = state.unlockSetupBusy,
                    error = state.error?.label(),
                    onPassphraseChange = viewModel::onUnlockPassphraseChanged,
                    onConfirmChange = viewModel::onUnlockPassphraseConfirmChanged,
                    onSubmit = viewModel::onUnlockSetupSubmit,
                    onSkip = {},
                    allowSkip = false,
                    biometricAvailable = state.biometricAvailable && promptHost != null,
                    biometricBusy = state.biometricBusy,
                    onChooseBiometric = {
                        promptHost?.let { viewModel.onChooseBiometric(it, promptCopy) }
                    },
                    onChoosePassphrase = viewModel::onChoosePassphrase,
                    showPassphrase = state.passphraseExpanded,
                    biometricChosen = state.biometricChosen,
                    onBack = viewModel::onBack,
                )
                Spacer(modifier = Modifier.height(4.dp))
                TextButton(
                    onClick = viewModel::onExitAdvancedUnlock,
                    enabled = !state.unlockSetupBusy && !state.biometricBusy,
                ) {
                    Text(stringResource(Res.string.device_protection_back))
                }
            }
            NewUserStep.Bootstrapping -> BootstrappingStep()
            NewUserStep.ChoosePlan -> {
                val planViewModel = koinViewModel<PlanStepViewModel>()
                val planState by planViewModel.state.collectAsStateWithLifecycle()
                // Back from the sign-in, the checkout or the code page: each is pushed over this step.
                LifecycleResumeEffect(planViewModel) {
                    planViewModel.onResumed()
                    onPauseOrDispose { }
                }
                LaunchedEffect(planState) {
                    if (planState == PlanStepState.Settled) viewModel.onSkipPlan()
                }
                ChoosePlanStep(
                    state = planState,
                    onSignIn = onSignIn,
                    onSubscribe = onSubscribe,
                    onHaveCode = onHaveCode,
                    onSkip = viewModel::onSkipPlan,
                )
            }
            NewUserStep.YoureSetUp -> YoureSetUpStep(
                onContinue = viewModel::onOpenDrive,
                syncFunded = state.syncFunded,
            )
            NewUserStep.Done -> CircularProgressIndicator()
        }
    }
}

@Composable
private fun NewUserError.label(): String = when (this) {
    is NewUserError.PassphraseTooShort ->
        stringResource(Res.string.error_passphrase_too_short, minLength)

    NewUserError.PassphrasesDoNotMatch ->
        stringResource(Res.string.error_passphrases_do_not_match)

    NewUserError.LocalUnlockSetupFailed ->
        stringResource(Res.string.new_user_error_local_unlock_setup_failed)

    NewUserError.BiometricFinalizeFailed ->
        stringResource(Res.string.new_user_error_biometric_finalize_failed)

    is NewUserError.BiometricEnrollFailed ->
        detail ?: stringResource(Res.string.new_user_error_biometric_enroll_failed)

    NewUserError.RealmBootstrapFailed ->
        stringResource(Res.string.new_user_error_realm_bootstrap_failed)
}

@Composable
private fun BootstrappingStep() {
    Text(
        text = stringResource(Res.string.new_user_registering),
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(32.dp))
    CircularProgressIndicator()
}

/**
 * The plan step: what syncing costs, said once, before the user lands in the app. A realm created
 * here is held local-only until it has a plan, and the device that started a realm cannot be rescued
 * by a peer, so a user who is never asked has a Tenshu that silently cannot reach another device.
 *
 * The account comes first, because only an account has a plan: signed out, the step asks for it and
 * says what it costs; signed in, it shows the plan the account holds and what it may still buy
 * ([PlanStepViewModel] decides, and passes the step when there is nothing to choose).
 *
 * ⚠ Never a gate. "Not now" is a full exit, and its caption says what skipping means.
 */
@Composable
internal fun ChoosePlanStep(
    state: PlanStepState,
    onSignIn: () -> Unit,
    onSubscribe: (productId: String) -> Unit,
    onHaveCode: () -> Unit,
    onSkip: () -> Unit,
) {
    when (state) {
        PlanStepState.Loading, PlanStepState.Settled -> CircularProgressIndicator()
        PlanStepState.SignedOut -> {
            Text(
                text = stringResource(Res.string.new_user_account_title),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(
                    Res.string.new_user_account_body,
                    stringResource(Res.string.account_picker_basic_price),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.new_user_account_cta))
            }
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = onHaveCode) {
                Text(stringResource(Res.string.account_picker_have_code))
            }
            TextButton(onClick = onSkip) {
                Text(stringResource(Res.string.new_user_plan_not_now))
            }
            Text(
                text = stringResource(Res.string.new_user_plan_skip_caption),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        is PlanStepState.Offers -> {
            Text(
                text = stringResource(Res.string.new_user_plan_title),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(Res.string.new_user_plan_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(20.dp))
            AccountPlanCards(
                currentProductId = state.currentProductId,
                offers = state.offers,
                onSubscribe = onSubscribe,
            )
            Spacer(modifier = Modifier.height(16.dp))
            val held = when (state.currentProductId) {
                CommerceProducts.FREE -> stringResource(Res.string.account_picker_free_title)
                CommerceProducts.BASIC -> stringResource(Res.string.account_picker_basic_title)
                CommerceProducts.PREMIUM -> stringResource(Res.string.account_picker_premium_title)
                else -> null
            }
            OutlinedButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (held != null) stringResource(Res.string.new_user_plan_continue_with, held)
                    else stringResource(Res.string.new_user_plan_not_now),
                )
            }
        }
    }
}

/**
 * §4.2 "You're set up" — the terminal screen of the new-user flow. The one CTA exits to Control's
 * home surface. Pairing and recovery are surfaced one tap later on Home; a plan was offered on the
 * step before this one, and Home's "Set up sync" card is the later route to it.
 */
@Composable
internal fun YoureSetUpStep(
    onContinue: () -> Unit,
    syncFunded: Boolean = false,
) {
    MarkOutline(size = 160.dp)
    Spacer(modifier = Modifier.height(24.dp))
    Text(
        text = stringResource(Res.string.new_user_youre_set_up),
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(16.dp))
    Text(
        text = stringResource(
            if (syncFunded) Res.string.new_user_youre_set_up_signed_in_body else Res.string.new_user_youre_set_up_body,
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
    Spacer(modifier = Modifier.height(32.dp))
    Button(
        onClick = onContinue,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(Res.string.new_user_continue))
    }
}
