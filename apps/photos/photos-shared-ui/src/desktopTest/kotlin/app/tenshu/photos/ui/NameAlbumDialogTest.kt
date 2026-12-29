package app.tenshu.photos.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import org.tenshu.ui.test.NoMotion

@OptIn(ExperimentalTestApi::class)
class NameAlbumDialogTest {

    @Test
    fun theNameFieldHasFocusWhenTheDialogOpens() = runComposeUiTest(effectContext = NoMotion) {
        setContent {
            TenshuTheme { NameAlbumDialog(onDismiss = {}, onConfirm = {}) }
        }

        onNodeWithTag(ALBUM_NAME_FIELD_TAG).assertIsFocused()
    }
}
