package ir.joje.vpn2

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ir.joje.vpn2.core.IpGeo
import kotlin.math.sin

/** Proton-style offline dotted world map. Land = coarse dot grid, no tiles. */
private val LAND = listOf(
    "        ####                                                        ",
    "     ##########        #   ##  ############################       ",
    "   #############      ### ##################################      ",
    "  ###############    #######################################    ",
    "   #############      #####################################     ",
    "    ###########        ###################################      ",
    "     #########          #################################       ",
    "      #######            ###############################        ",
    "       #####              #############################         ",
    "        ####               ###########################          ",
    "         ###                #########################           ",
    "         ###                 #######################            ",
    "          ##                  #####################             ",
    "          ##                   ###################      #       ",
    "           #                    #################     ###      ",
    "           #                     ###############   #####       ",
    "           #                      #############   #######      ",
    "            #                      ###########     #####       ",
    "            #                       #########       ###        ",
    "             #                       #######         #         ",
    "             #                        #####                    ",
    "              #                        ###                     ",
    "              #                         #                      ",
)

@Composable
fun WorldMap(connected: Boolean, geo: IpGeo.Info?) {
    Canvas(Modifier.fillMaxWidth().height(240.dp)) {
        val rows = LAND.size; val cols = LAND.maxOf { it.length }
        val dx = size.width / cols; val dy = size.height / rows
        val land = Color(0xFF2A2A2A)
        fun proj(lat: Double, lon: Double) = Offset(
            ((lon + 180.0) / 360.0 * size.width).toFloat(),
            ((90.0 - lat) / 180.0 * size.height).toFloat())
        val dest = if (connected && geo != null && !geo.lat.isNaN()) proj(geo.lat, geo.lon) else null
        for (r in LAND.indices) for (c in LAND[r].indices) {
            if (LAND[r][c] != '#') continue
            val p = Offset(c * dx + dx / 2, r * dy + dy / 2)
            val nearDest = dest != null &&
                (p.x - dest.x) * (p.x - dest.x) + (p.y - dest.y) * (p.y - dest.y) < 900f
            drawCircle(if (nearDest) Teal else land, if (nearDest) 3.2f else 2.4f, p)
        }
        val iran = proj(32.0, 53.0)
        drawCircle(Color.White, 5f, iran)
        if (dest != null) {
            var prev = iran
            for (i in 1..32) {
                val t = i / 32f
                val x = iran.x + (dest.x - iran.x) * t
                val y = iran.y + (dest.y - iran.y) * t - 60f * sin(t * 3.14f)
                if (i % 2 == 0) drawLine(Pink, prev, Offset(x, y), strokeWidth = 3f)
                prev = Offset(x, y)
            }
            drawCircle(Teal, 22f, dest, alpha = 0.25f)
            drawCircle(Teal, 8f, dest)
        }
    }
}
