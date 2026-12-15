/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxproxy

import android.content.Context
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
import mozilla.components.compose.menu.data.MenuItemBadge
import mozilla.components.compose.menu.data.MenuItemTitle
import mozilla.components.compose.menu.data.StandardMenuItem
import mozilla.components.compose.menu.store.MenuEvent
import mozilla.components.compose.menu.ui.MenuItemIconRes
import mozilla.components.compose.menu.ui.MenuItemState
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.NavGraphDirections
import org.mozilla.fenix.R
import org.mozilla.fenix.components.menu.MenuHost
import org.mozilla.fenix.components.menu.MenuItemProvider
import org.mozilla.fenix.components.menu.MenuTarget
import org.mozilla.fenix.goxray.XrayController
import org.mozilla.fenix.goxray.XraySettingsDialog
import org.mozilla.fenix.goxray.goxXrayDirectSites
import org.mozilla.fenix.goxray.goxXrayProxySites
import org.mozilla.fenix.utils.Settings

/** Menu events of the gox menu items. */
sealed interface GoxMenuEvent : MenuEvent {
    /** Open the DNS over HTTPS settings. */
    data object Dns : GoxMenuEvent

    /** Open the current page the other way: directly, or through the proxy. */
    data object ProxySwitch : GoxMenuEvent

    /** Turn the built-in Xray on or off. */
    data object XrayToggle : GoxMenuEvent
}

/** Menu item opening the DNS over HTTPS settings. */
class DnsMenuItemProvider(private val target: MenuTarget) : MenuItemProvider {
    override val itemsFlow: StateFlow<List<MenuItem>> =
        MutableStateFlow(
            listOf(if (target == MenuTarget.CustomizeMenu) DEFAULT_ITEM else DEFAULT_ITEM.copy(onClickEvent = GoxMenuEvent.Dns))
        )

    // The menu preview shows items but does nothing on a tap.
    override fun handles(event: MenuEvent) = target != MenuTarget.Preview && event == GoxMenuEvent.Dns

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

/** Menu item opening the current page directly when it is proxied, or through the proxy otherwise. */
class ProxySwitchMenuItemProvider(
    private val browserStore: BrowserStore,
    private val target: MenuTarget,
    private val settings: Settings,
    private val loadUrl: (url: String, tabId: String) -> Unit,
    private val context: Context,
    private val reload: (tabId: String) -> Unit,
    scope: CoroutineScope,
) : MenuItemProvider {
    override val itemsFlow: StateFlow<List<MenuItem>> =
        if (target == MenuTarget.CustomizeMenu) {
            MutableStateFlow(listOf(item(direct = false))).asStateFlow()
        } else if (target == MenuTarget.Preview) {
            MutableStateFlow(listOf(item(direct = false).copy(onClickEvent = GoxMenuEvent.ProxySwitch))).asStateFlow()
        } else {
            browserStore.stateFlow
                .map { listOfNotNull(it.switchItem()) }
                .stateIn(
                    scope = scope,
                    started = SharingStarted.Eagerly,
                    initialValue = listOfNotNull(browserStore.state.switchItem()),
                )
        }

    override fun handles(event: MenuEvent) = target != MenuTarget.Preview && event == GoxMenuEvent.ProxySwitch

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        val tab = target.browserSessionFrom(browserStore.state) ?: return
        if (XrayController.isActive(settings)) {
            val host = ProxyRouting.hostOf(tab.content.url) ?: return
            menu.dismiss()
            val direct = XrayController.sites(settings.goxXrayDirectSites).toMutableList()
            val proxied = XrayController.sites(settings.goxXrayProxySites).toMutableList()
            if (direct.any { host == it || host.endsWith(".$it") }) {
                direct.removeAll { host == it || host.endsWith(".$it") }
                proxied += host
            } else {
                proxied.removeAll { host == it || host.endsWith(".$it") }
                direct += host
            }
            settings.goxXrayDirectSites = direct.distinct().joinToString(", ")
            settings.goxXrayProxySites = proxied.distinct().joinToString(", ")
            XraySettingsDialog.applyWithToast(context) { reload(tab.id) }
            return
        }
        val switch = GoxProxy.switchFor(settings, tab.content.url) ?: return
        menu.dismiss()
        loadUrl(switch.url, tab.id)
    }

    private fun BrowserState.switchItem(): MenuItem? {
        val url = target.browserSessionFrom(this)?.content?.url ?: return null
        if (XrayController.isActive(settings)) {
            val host = ProxyRouting.hostOf(url) ?: return null
            val isDirect = XrayController.sites(settings.goxXrayDirectSites).any { host == it || host.endsWith(".$it") }
            return StandardMenuItem(
                title = MenuItemTitle(Text.Resource(if (isDirect) R.string.gox_xray_site_proxy else R.string.gox_xray_site_direct)),
                icon = MenuItemIconRes(iconsR.drawable.mozac_ic_globe_24),
                onClickEvent = GoxMenuEvent.ProxySwitch,
            )
        }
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

/** Menu item opening the Xray page; the badge shows whether Xray is on. */
class XrayMenuItemProvider(
    private val context: Context,
    private val target: MenuTarget,
    private val settings: Settings,
) : MenuItemProvider {
    override val itemsFlow: StateFlow<List<MenuItem>> =
        MutableStateFlow(listOf(if (target == MenuTarget.CustomizeMenu) item() else item().copy(onClickEvent = GoxMenuEvent.XrayToggle)))

    override fun handles(event: MenuEvent) = target != MenuTarget.Preview && event == GoxMenuEvent.XrayToggle

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        // Like tapping v2rayNG's icon: open the Xray page; start/stop and node choice live there.
        menu.dismiss()
        XraySettingsDialog.show(context) {}
    }

    private fun item(): StandardMenuItem {
        val on = XrayController.isActive(settings)
        return StandardMenuItem(
            title = MenuItemTitle(Text.Resource(R.string.gox_xray_title)),
            icon = MenuItemIconRes(iconsR.drawable.mozac_ic_globe_24),
            badge = MenuItemBadge(text = Text.String(if (on) "开" else "关"), state = if (on) MenuItemState.ACTIVE else MenuItemState.DEFAULT),
        )
    }
}
