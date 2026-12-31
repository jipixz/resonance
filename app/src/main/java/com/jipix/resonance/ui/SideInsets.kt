package com.jipix.resonance.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Keeps content clear of whatever sits on the *sides* of the screen: in
 * landscape that is the camera cutout and, with three-button navigation, the
 * whole navigation bar. Apply it after the background, so colour still reaches
 * the edge and only the content moves in.
 */
@Composable
fun Modifier.sideInsetsPadding(): Modifier =
    windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
