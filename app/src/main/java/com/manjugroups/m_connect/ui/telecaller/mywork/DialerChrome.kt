package com.manjugroups.m_connect.ui.telecaller.mywork

import android.content.res.Configuration
import android.graphics.Color
import androidx.fragment.app.Fragment
import com.manjugroups.m_connect.MainActivity
import com.manjugroups.m_connect.R

/**
 * Status-bar strip + tab bar for the telecalling detail screens (same rule as
 * LeadsFragment): the strip takes the screen's surface colour, so the header
 * never draws under the status bar; the tab bar hides.
 */
object DialerChrome {
    fun apply(fragment: Fragment) {
        val activity = fragment.activity as? MainActivity ?: return
        val night = (fragment.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        activity.setTopBarAppearance(WorkChips.color(fragment.requireContext(), R.attr.colorSurfacePrimary), !night)
        activity.setTabBarVisible(false)
    }

    fun restore(fragment: Fragment) {
        val activity = fragment.activity as? MainActivity ?: return
        activity.setTopBarAppearance(Color.parseColor("#FEFEFE"), true)
        activity.setTabBarVisible(true)
    }
}
