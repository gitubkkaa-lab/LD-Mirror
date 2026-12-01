package com.ldmirror.app.ui

import android.app.Activity
import android.content.res.Configuration
import com.ldmirror.app.R
import com.ldmirror.app.core.Presets

object Themes {
    /** Aplica o tema escolhido (sistema / claro / escuro) antes do setContentView. */
    fun apply(a: Activity) {
        val pref = Presets.prefs(a).getString("theme", "system")
        val dark = when (pref) {
            "dark" -> true
            "light" -> false
            else -> (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        a.setTheme(if (dark) R.style.AppTheme_Dark else R.style.AppTheme_Light)
    }
}
