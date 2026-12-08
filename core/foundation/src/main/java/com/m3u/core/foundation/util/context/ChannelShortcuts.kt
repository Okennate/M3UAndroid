package com.m3u.core.foundation.util.context

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.graphics.drawable.IconCompat
import com.m3u.core.foundation.Contracts

private const val SHORTCUT_ICON_MAX_SIZE = 192

/**
 * Intent used by channel shortcuts.
 *
 * NEW_TASK + CLEAR_TOP reuses an already running player (delivered via onNewIntent)
 * instead of stacking a second PlayerActivity in Android Recents.
 */
fun channelShortcutIntent(context: Context, channelId: Int): Intent =
    Intent(Intent.ACTION_VIEW).apply {
        component = ComponentName.createRelative(context, Contracts.PLAYER_ACTIVITY)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        putExtra(Contracts.PLAYER_SHORTCUT_CHANNEL_ID, channelId)
    }

/**
 * Shortcut icons travel through binder to the launcher, which rejects large bitmaps
 * (TransactionTooLargeException), so cover images are scaled down first.
 */
fun Bitmap.toShortcutIcon(): IconCompat {
    val longest = maxOf(width, height)
    val scaled = if (longest <= SHORTCUT_ICON_MAX_SIZE) {
        this
    } else {
        val ratio = SHORTCUT_ICON_MAX_SIZE.toFloat() / longest
        Bitmap.createScaledBitmap(
            this,
            (width * ratio).toInt().coerceAtLeast(1),
            (height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }
    return IconCompat.createWithBitmap(scaled)
}
