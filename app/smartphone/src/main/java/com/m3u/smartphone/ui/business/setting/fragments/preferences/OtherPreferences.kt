package com.m3u.smartphone.ui.business.setting.fragments.preferences

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.m3u.core.foundation.util.basic.title
import com.m3u.i18n.R.string
import com.m3u.smartphone.ui.material.components.Preference

@Composable
internal fun OtherPreferences(
    versionName: String,
    versionCode: Int,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
    ) {
        Preference(
            title = stringResource(string.feat_setting_app_version).title(),
            content = "$versionName ($versionCode)",
            icon = Icons.Rounded.Info,
        )
    }
}
