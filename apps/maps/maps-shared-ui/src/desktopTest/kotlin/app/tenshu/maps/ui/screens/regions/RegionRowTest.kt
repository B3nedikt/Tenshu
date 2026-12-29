package app.tenshu.maps.ui.screens.regions

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.maps.model.RegionItem
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import org.tenshu.ui.test.NoMotion

/** A list of regions does not read as a list of bare "Get" buttons: each names its region. */
@OptIn(ExperimentalTestApi::class)
class RegionRowTest {

    @Test
    fun eachGetButtonNamesItsRegion() = runComposeUiTest(effectContext = NoMotion) {
        var got: String? = null
        setContent {
            TenshuTheme {
                Column {
                    RegionRow(RegionItem("by", "Bavaria", 10_000_000, installed = false), onDownload = { got = "by" }, onDelete = {})
                    RegionRow(RegionItem("be", "Berlin", 2_000_000, installed = false), onDownload = { got = "be" }, onDelete = {})
                }
            }
        }
        onNode(hasContentDescription("Get Berlin") and hasClickAction()).performClick()
        assertEquals("be", got)
        onNode(hasContentDescription("Get Bavaria") and hasClickAction()).assertExists()
    }
}
