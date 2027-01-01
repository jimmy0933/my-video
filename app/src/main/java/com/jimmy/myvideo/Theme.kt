package com.jimmy.myvideo

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

val Panel = Color(0xFF16181C)
val PanelHigh = Color(0xFF2F3336)
val Green = Color(0xFF00BA7C)
val Soft = Color(0xFF8B98A5)
val Bright = Color(0xFFE7E9EA)
val Red = Color(0xFFF4212E)
val Warm = Color(0xFFFFBC92)

@Composable
fun MyVideoTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Green, onPrimary = Color.Black, secondary = Green, onSecondary = Color.Black,
        background = Color.Black, surface = Panel, surfaceVariant = Panel,
        surfaceContainer = Panel, surfaceContainerHigh = Color(0xFF202327),
        surfaceContainerHighest = PanelHigh,
        onBackground = Bright, onSurface = Bright, onSurfaceVariant = Soft, outline = PanelHigh
    ), content = content
)

/** The few icons that are not in the small core set (the full set is about 30 MB). */
object AppIcons {
    private fun icon(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(addPathNodes(path), fill = SolidColor(Color.Black)).build()

    val Download by lazy { icon("Download", "M19,9h-4V3H9v6H5l7,7 7,-7zM5,18v2h14v-2H5z") }
    val Pause by lazy { icon("Pause", "M6,19h4V5H6v14zM14,5v14h4V5h-4z") }
    val Sound by lazy { icon("Sound", "M3,9v6h4l5,5V4L7,9H3zM16.5,12c0,-1.77 -1.02,-3.29 -2.5,-4.03v8.05c1.48,-0.73 2.5,-2.25 2.5,-4.02zM14,3.23v2.06c2.89,0.86 5,3.54 5,6.71s-2.11,5.85 -5,6.71v2.06c4.01,-0.91 7,-4.49 7,-8.77s-2.99,-7.86 -7,-8.77z") }
    val Muted by lazy { icon("Muted", "M3,9v6h4l5,5V4L7,9H3zM22,9.91L20.59,8.5 18,11.09 15.41,8.5 14,9.91 16.59,12.5 14,15.09 15.41,16.5 18,13.91 20.59,16.5 22,15.09 19.41,12.5z") }
    val Bookmark by lazy { icon("Bookmark", "M17,3H7c-1.1,0 -1.99,0.9 -1.99,2L5,21l7,-3 7,3V5c0,-1.1 -0.9,-2 -2,-2z") }
    val BookmarkEmpty by lazy { icon("BookmarkEmpty", "M17,3H7c-1.1,0 -1.99,0.9 -1.99,2L5,21l7,-3 7,3V5c0,-1.1 -0.9,-2 -2,-2zM17,18l-5,-2.18L7,18V5h10v13z") }
    val Movie by lazy { icon("Movie", "M18,4l2,4h-3l-2,-4h-2l2,4h-3l-2,-4H8l2,4H7L5,4H4C2.9,4 2,4.9 2,6v12c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V4H18z") }
    val Library by lazy { icon("Library", "M4,6H2v14c0,1.1 0.9,2 2,2h14v-2H4V6zM20,2H8c-1.1,0 -2,0.9 -2,2v12c0,1.1 0.9,2 2,2h12c1.1,0 2,-0.9 2,-2V4C22,2.9 21.1,2 20,2zM20,16H8V4h12V16zM12,5.5v9l6,-4.5L12,5.5z") }
    val OpenPage by lazy { icon("OpenPage", "M19,19H5V5h7V3H5c-1.11,0 -2,0.9 -2,2v14c0,1.1 0.89,2 2,2h14c1.1,0 2,-0.9 2,-2v-7h-2v7zM14,3v2h3.59l-9.83,9.83 l1.41,1.41L19,6.41V10h2V3h-7z") }
}
