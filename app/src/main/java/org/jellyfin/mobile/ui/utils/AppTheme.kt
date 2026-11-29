package org.jellyfin.mobile.ui.utils

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Shapes
import androidx.compose.material.darkColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import com.omniastream.ui.OmniaColors

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val colors = remember {
        @Suppress("MagicNumber")
        // Omnia: the omniastream.com palette (com.omniastream.ui.OmniaColors).
        darkColors(
            primary = OmniaColors.Gold,
            primaryVariant = OmniaColors.MaroonDeep,
            secondary = OmniaColors.Gold,
            background = OmniaColors.Maroon,
            surface = OmniaColors.MaroonMid,
            error = OmniaColors.Error,
            onPrimary = OmniaColors.MaroonDeep,
            onSecondary = OmniaColors.MaroonDeep,
            onBackground = OmniaColors.Cream,
            onSurface = OmniaColors.Cream,
            onError = OmniaColors.Ink,
        )
    }
    MaterialTheme(
        colors = colors,
        shapes = Shapes(
            small = RoundedCornerShape(4.dp),
            medium = RoundedCornerShape(8.dp),
            large = RoundedCornerShape(0.dp),
        ),
        content = content,
    )
}
