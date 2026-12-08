package com.mochyy.mochymusic.ui.screens.settings.modules

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.module.ModuleChoice
import com.mochyy.mochymusic.module.ServiceIds
import com.mochyy.mochymusic.modules.ModuleEntry
import com.mochyy.mochymusic.modules.ModuleOrigin

// translated text for bundled and official service modules on screen only, their ids and saved picks stay the same
@Composable
internal fun builtInModuleDescription(entry: ModuleEntry): String {
    val isBuiltInOrOfficial = entry.origin == ModuleOrigin.BuiltIn || (entry.origin is ModuleOrigin.Pack && entry.origin.official)
    if (!isBuiltInOrOfficial) return entry.module.info.description
    val resource = when (entry.id) {
        ServiceIds.SPOTIFY -> R.string.builtin_module_spotify_description
        else -> return entry.module.info.description
    }
    return stringResource(resource)
}

// outside modules and choices we don't know keep their own text, new options included
@Composable
internal fun builtInModuleChoice(entry: ModuleEntry, choice: ModuleChoice): ModuleChoice {
    return choice
}
