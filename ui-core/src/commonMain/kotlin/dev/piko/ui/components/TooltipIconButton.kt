package dev.piko.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 带文字提示的图标按钮。桌面上鼠标悬停即显示，触屏上长按显示；快捷键写在提示里，
 * 这是它唯一能被发现的地方。
 *
 * [dense] 把触控区从标准的 48dp 收到 40dp（图标本身 22→20dp），一排图标多的时候能挤得下。
 * 只有明确要求紧凑的行（海报墙顶栏那种连着五六个按钮的）才用，别当默认。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TooltipIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shortcut: String? = null,
    enabled: Boolean = true,
    tint: Color = Color.Unspecified,
    dense: Boolean = false,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(if (shortcut != null) "$label ($shortcut)" else label) } },
        state = rememberTooltipState(),
        modifier = modifier,
    ) {
        // IconButton 默认会被 M3 撑到 48dp 的最小交互尺寸；要真收紧就得连这个一起关掉，
        // 否则 size(40.dp) 之后外面还是多加一圈透明边
        CompositionLocalProvider(
            LocalMinimumInteractiveComponentSize provides if (dense) {
                Dp.Unspecified
            } else {
                LocalMinimumInteractiveComponentSize.current
            },
        ) {
            IconButton(
                onClick = onClick,
                enabled = enabled,
                modifier = if (dense) Modifier.size(DenseButtonSize) else Modifier,
            ) {
                val iconModifier = if (dense) Modifier.size(DenseIconSize) else Modifier
                if (tint == Color.Unspecified) {
                    Icon(icon, contentDescription = label, modifier = iconModifier)
                } else {
                    Icon(icon, contentDescription = label, tint = tint, modifier = iconModifier)
                }
            }
        }
    }
}

/** 紧凑图标的触摸区；比 M3 的 48dp 小，但仍在能按准的范围里。 */
private val DenseButtonSize = 40.dp
private val DenseIconSize = 20.dp
