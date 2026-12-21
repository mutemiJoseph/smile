package io.giktek.smile.ui

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The visual language, in one place.
 *
 * Drawn from the launcher icon so the app and its icon read as one object: bone
 * white against near-black, with iOS yellow as the single accent, the palette of the skeuomorphic TLR
 * rather than the blue-grey default every camera app arrives with.
 *
 * "Glass" here is a scrim and a gradient, not a blur. A live preview invalidates
 * every frame, which defeats the caching that makes platform blur affordable — it
 * measured at 4–8 ms of a 12–18 ms budget. Over moving video the eye cannot tell the
 * difference, and the milliseconds buy image quality instead.
 */
object Smile {
    val Bone = Color(0xFFF2EFEA)        // primary text, shutter
    /**
     * The one accent, selection only: iOS system yellow. It replaced the icon's
     * champagne so the zoom wheel and controls read as the iPhone controls they
     * are modelled on.
     */
    val Accent = Color(0xFFFFD60A)
    val Dim = Color(0xFF8E8794)         // inactive text
    val Ink = Color(0xFF07070A)         // true black ground
    val Record = Color(0xFFE5484D)

    /** Top chrome: darkest at the edge, clearing toward the frame. */
    val TopScrim = Brush.verticalGradient(
        listOf(Color(0xC605050A), Color(0x6605050A), Color(0x0005050A)))
    /** Bottom chrome: the controls sit on this, so it carries more weight. */
    // Tuned against a bright, busy frame (a white notebook): a gentler ramp left the
    // inactive mode labels unreadable. Controls must stay legible over *any* scene,
    // so the scrim is sized for the worst case rather than an average one.
    val BottomScrim = Brush.verticalGradient(
        listOf(Color(0x0005050A), Color(0x7A05050A), Color(0xCC05050A), Color(0xF205050A)))

    /** Behind the preset arc, which sits above the main bottom gradient. */
    val ArcScrim = Brush.verticalGradient(
        listOf(Color(0x3305050A), Color(0xA605050A), Color(0xCC05050A)))

    /** A panel that reads as glass without costing a blur. */
    val Pane = Brush.verticalGradient(listOf(Color(0x40FFFFFF), Color(0x14FFFFFF)))
    val Hairline = Color(0x33FFFFFF)

    val TabText = 11.sp
    val TabTracking = 1.6.sp
    val ShutterOuter = 74.dp
    val ShutterInner = 62.dp
    val ControlSize = 42.dp
}
