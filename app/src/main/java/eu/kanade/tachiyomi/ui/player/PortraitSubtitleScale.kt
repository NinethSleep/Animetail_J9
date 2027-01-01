package eu.kanade.tachiyomi.ui.player

import android.content.res.Configuration

internal fun portraitSubtitleScale(configuration: Configuration): Double =
    if (configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
        configuration.screenWidthDp in 1 until 600
    ) {
        0.65
    } else {
        1.0
    }
