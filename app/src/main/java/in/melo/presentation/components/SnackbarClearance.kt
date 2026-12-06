/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.components

import androidx.compose.ui.unit.Dp

/**
 * How far above the bottom edge a snackbar sits so nothing covers it. It is the mini player's own
 * arithmetic (the sheet's collapsed top is `container - miniHeight - bottomMargin - spacer`, see
 * calculatePlayerSheetCollapsedTargetY), plus one spacer of air. [bottomMargin] already holds the
 * system navigation inset and the app's navigation bar, so window insets are respected.
 */
object SnackbarClearance {
    /** [hasMiniPlayer] false: nothing sits above the bar, so the snackbar clears just the bar. */
    fun bottom(bottomMargin: Dp, hasMiniPlayer: Boolean): Dp =
        bottomMargin + MiniPlayerBottomSpacer + if (hasMiniPlayer) MiniPlayerHeight + MiniPlayerBottomSpacer else Dp(0f)
}
