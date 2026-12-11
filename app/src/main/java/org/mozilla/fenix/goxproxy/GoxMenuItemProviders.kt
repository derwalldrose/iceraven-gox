/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxproxy

import android.app.Activity
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import mozilla.components.browser.state.state.BrowserState
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.compose.base.text.Text
import mozilla.components.compose.menu.data.MenuItem
import mozilla.components.compose.menu.data.MenuItemTitle
import mozilla.components.compose.menu.data.StandardMenuItem
import mozilla.components.compose.menu.store.MenuEvent
import mozilla.components.compose.menu.ui.MenuItemIconRes
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.NavGraphDirections
import org.mozilla.fenix.R
import org.mozilla.fenix.components.menu.MenuHost
import org.mozilla.fenix.components.menu.MenuItemProvider
import org.mozilla.fenix.components.menu.MenuTarget
import org.mozilla.fenix.goxai.AiChatActivity
import org.mozilla.fenix.utils.Settings

/** Menu events of the gox menu items. */
sealed interface GoxMenuEvent : MenuEvent {
    /** Open the DNS over HTTPS settings. */
    data object Dns : GoxMenuEvent

    /** Open the AI chat. */
    data object AiChat : GoxMenuEvent

    /** Open the current page the other way: directly, or through the proxy. */
    data object ProxySwitch : GoxMenuEvent
}

/** Menu item opening the DNS over HTTPS settings. */
class DnsMenuItemProvider(target: MenuTarget) : MenuItemProvider {
    override val itemsFlow: StateFlow<List<MenuItem>> =
        MutableStateFlow(
            listOf(if (target == MenuTarget.CustomizeMenu) DEFAULT_ITEM else DEFAULT_ITEM.copy(onClickEvent = GoxMenuEvent.Dns))
        )

    override fun handles(event: MenuEvent) = event == GoxMenuEvent.Dns

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        menu.navigate(NavGraphDirections.actionGlobalDohSettingsFragment())
    }

    private companion object {
        val DEFAULT_ITEM =
            StandardMenuItem(
                title = MenuItemTitle(Text.Resource(R.string.browser_menu_dns_short)),
                icon = MenuItemIconRes(iconsR.drawable.mozac_ic_globe_24),
            )
    }
}

/** Menu item opening the AI chat. */
class AiChatMenuItemProvider(private val context: Context, target: MenuTarget) : MenuItemProvider {
    override val itemsFlow: StateFlow<List<MenuItem>> =
        MutableStateFlow(
            listOf(
                if (target == MenuTarget.CustomizeMenu) DEFAULT_ITEM else DEFAULT_ITEM.copy(onClickEvent = GoxMenuEvent.AiChat)
            )
        )

    override fun handles(event: MenuEvent) = event == GoxMenuEvent.AiChat

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        menu.dismiss()
        val intent = Intent(context, AiChatActivity::class.java)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private companion object {
        val DEFAULT_ITEM =
            StandardMenuItem(
                title = MenuItemTitle(Text.Resource(R.string.gox_ai_chat)),
                icon = MenuItemIconRes(iconsR.drawable.mozac_ic_sparkle_24),
            )
    }
}

/** Menu item opening the current page directly when it is proxied, or through the proxy otherwise. */
class ProxySwitchMenuItemProvider(
    private val browserStore: BrowserStore,
    private val target: MenuTarget,
    private val settings: Settings,
    private val loadUrl: (url: String, tabId: String) -> Unit,
    scope: CoroutineScope,
) : MenuItemProvider {
    override val itemsFlow: StateFlow<List<MenuItem>> =
        if (target == MenuTarget.CustomizeMenu) {
            MutableStateFlow(listOf(item(direct = false))).asStateFlow()
        } else {
            browserStore.stateFlow
                .map { listOfNotNull(it.switchItem()) }
                .stateIn(
                    scope = scope,
                    started = SharingStarted.Eagerly,
                    initialValue = listOfNotNull(browserStore.state.switchItem()),
                )
        }

    override fun handles(event: MenuEvent) = event == GoxMenuEvent.ProxySwitch

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        val tab = target.browserSessionFrom(browserStore.state) ?: return
        val switch = GoxProxy.switchFor(settings, tab.content.url) ?: return
        menu.dismiss()
        loadUrl(switch.url, tab.id)
    }

    private fun BrowserState.switchItem(): MenuItem? {
        val url = target.browserSessionFrom(this)?.content?.url ?: return null
        val switch = GoxProxy.switchFor(settings, url) ?: return null
        return item(switch.direct).copy(onClickEvent = GoxMenuEvent.ProxySwitch)
    }

    private fun item(direct: Boolean) =
        StandardMenuItem(
            title =
                MenuItemTitle(
                    Text.Resource(if (direct) R.string.gox_proxy_open_direct else R.string.gox_proxy_open_via_proxy)
                ),
            icon = MenuItemIconRes(iconsR.drawable.mozac_ic_globe_24),
        )
}
