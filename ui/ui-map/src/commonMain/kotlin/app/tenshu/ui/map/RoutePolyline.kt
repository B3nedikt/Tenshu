package app.tenshu.ui.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tenshu.basemap.fitRouteToSurface

/**
 * A route polyline overlaid on the basemap (`maps-region-delivery.md` R6 — Timeline trip routes;
 * Maps map-of-all-places). Pass it inside [OfflineBasemap]'s content slot.
 *
 * Draws the route's **true shape** with no tiles behind it, fitted and centred by
 * [fitRouteToSurface]. It is not anchored to a map: [RouteBasemap]'s live renders draw a real line
 * layer instead, and this is what a surface without map data shows.
 */
@Composable
fun BoxScope.RoutePolyline(
    route: List<BasemapCoord>,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = 3.dp,
    inset: Dp = 20.dp,
) {
    if (route.size < 2) return
    Canvas(modifier.matchParentSize().padding(inset)) {
        if (size.minDimension <= 0f) return@Canvas
        val points = fitRouteToSurface(route, size.width.toDouble(), size.height.toDouble())
            .map { (x, y) -> Offset(x.toFloat(), y.toFloat()) }
        val path = Path().apply {
            moveTo(points.first().x, points.first().y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        // Endpoint dots so start/end read clearly.
        val dot = strokeWidth.toPx() * 1.6f
        drawCircle(color, radius = dot, center = points.first())
        drawCircle(color, radius = dot, center = points.last())
    }
}
