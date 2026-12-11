package app.tenshu.ui.feedback

import androidx.compose.runtime.Composable
import app.tenshu.ui.resources.Res
import app.tenshu.ui.resources.control_blocked_body
import app.tenshu.ui.resources.control_blocked_title
import org.jetbrains.compose.resources.stringResource

/**
 * The words for `UnreachableReason.Blocked`: the phone refused to start Tenshu Control, so this app
 * cannot load. One sentence for every app, like [appControlCheckingLabel], because nothing in it is
 * the app's own: what is lost is everything, and the fix is the same phone setting in every app.
 *
 * ⚠⚠ It must name the setting, not ask the user to wait. A blocked Control does not come back by
 * itself; that is the whole difference from the transport case.
 *
 * Pair it with [rememberControlBannerAction], which offers *Open Control* for this reason.
 */
@Composable
fun appControlBlockedLabel(): String = stringResource(Res.string.control_blocked_body)

/**
 * The wall title for `UnreachableReason.Blocked`, for the apps that wall (Drive, Home, Mia). ⚠ Not
 * the app's own wall title: those say *"Set up Tenshu Control"*, which is wrong here; Control is set
 * up, the phone will not start it.
 */
@Composable
fun appControlBlockedTitle(): String = stringResource(Res.string.control_blocked_title)
