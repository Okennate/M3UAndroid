package com.m3u.smartphone.ui.material.components

import android.graphics.Color
import android.view.Surface
import android.view.accessibility.CaptioningManager
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import com.m3u.core.foundation.architecture.preferences.ClipMode

@Immutable
data class PlayerState(
    val player: Player?,
    @ClipMode val clipMode: Int,
    val keepScreenOn: Boolean
) {
    var surface: Surface? by mutableStateOf(null)
}

@Composable
fun rememberPlayerState(
    player: Player?,
    @ClipMode clipMode: Int = ClipMode.ADAPTIVE,
    keepScreenOn: Boolean = false, // screen-on is handled per window in PlayerActivity
): PlayerState {
    return remember(
        player,
        clipMode,
        keepScreenOn
    ) {
        PlayerState(
            player,
            clipMode,
            keepScreenOn
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
fun Player(
    state: PlayerState,
    modifier: Modifier = Modifier
) {
    val player = state.player
    val keepScreenOn = state.keepScreenOn
    val clipMode = state.clipMode

    AndroidView(
        modifier = modifier,
        factory = { context ->
            (android.view.LayoutInflater.from(context).inflate(
                com.m3u.smartphone.R.layout.view_player_texture,
                null,
                false
            ) as PlayerView).apply {
                useController = false
                subtitleView?.apply {
                    // Follow the system caption settings (font, color, edge/outline, size),
                    // but never draw a background or window behind the text.
                    val systemStyle = context.getSystemService(CaptioningManager::class.java)
                        ?.let { CaptionStyleCompat.createFromCaptionStyle(it.userStyle) }
                        ?: CaptionStyleCompat.DEFAULT
                    setApplyEmbeddedStyles(false)
                    setApplyEmbeddedFontSizes(false)
                    setStyle(
                        CaptionStyleCompat(
                            systemStyle.foregroundColor,
                            Color.TRANSPARENT,
                            Color.TRANSPARENT,
                            systemStyle.edgeType,
                            systemStyle.edgeColor,
                            systemStyle.typeface
                        )
                    )
                    setUserDefaultTextSize()
                }
            }
        },
        update = { view ->
            view.apply {
                this.player = player
                setKeepScreenOn(keepScreenOn)
                resizeMode = when (clipMode) {
                    ClipMode.ADAPTIVE -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    ClipMode.CLIP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    ClipMode.STRETCHED -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            }
        },
        onRelease = {
            it.player = null
            it.keepScreenOn = false
        }
    )
}
