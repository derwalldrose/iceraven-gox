/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.goxray

import mozilla.components.support.ktx.android.content.booleanPreference
import mozilla.components.support.ktx.android.content.intPreference
import mozilla.components.support.ktx.android.content.stringPreference
import org.mozilla.fenix.utils.Settings

// gox settings, kept out of upstream's Settings.kt so merges stay simple. The keys equal the
// names in preference_keys.xml, which preferences.xml still uses for the settings entries.

/** Web proxy address prefix such as `https://proxy.example.com/token/`; empty turns routing off. */
var Settings.goxProxyPrefix by stringPreference("pref_key_gox_proxy_prefix", "")

/** Built-in Xray: browser traffic goes through the selected node while this is on. */
var Settings.goxXrayEnabled by booleanPreference("pref_key_gox_xray_enabled", false)

/** Xray nodes, one share link (or one-line outbound JSON) per line. */
var Settings.goxXrayNodes by stringPreference("pref_key_gox_xray_nodes", "")

var Settings.goxXraySelected by intPreference("pref_key_gox_xray_selected", 0)

/** `bypass_cn` (mainland China sites direct) or `global`. */
var Settings.goxXrayMode by stringPreference("pref_key_gox_xray_mode", "bypass_cn")

var Settings.goxXrayDoh by stringPreference("pref_key_gox_xray_doh", "")

/** Sites that always go direct / always through the node, comma separated. */
var Settings.goxXrayDirectSites by stringPreference("pref_key_gox_xray_direct_sites", "")

var Settings.goxXrayProxySites by stringPreference("pref_key_gox_xray_proxy_sites", "")

/** Xray routing rules as JSON (see XrayRouting); empty means the preset for [goxXrayMode]. */
var Settings.goxXrayRules by stringPreference("pref_key_gox_xray_rules", "")

/** Xray routing.domainStrategy: AsIs (default, like v2rayNG), IPIfNonMatch or IPOnDemand. */
var Settings.goxXrayDomainStrategy by stringPreference("pref_key_gox_xray_domain_strategy", "AsIs")

/** Xray core settings (fragment, mux, DNS, latency test) as JSON, see XrayCoreOptions. */
var Settings.goxXrayCore by stringPreference("pref_key_gox_xray_core", "")

/** Xray subscriptions as JSON, see XrayProfiles. */
var Settings.goxXraySubs by stringPreference("pref_key_gox_xray_subs", "")

/** "后台与 VPN" settings as JSON, see ProxyServiceOptions. */
var Settings.goxProxyService by stringPreference("pref_key_gox_proxy_service", "")

/** EasyTier settings as JSON, see EasyTierOptions. */
var Settings.goxEasyTier by stringPreference("pref_key_gox_easytier", "")

/** Let Gecko reach the bridge on a 127.0.0.1 port instead of the unix socket file. */
var Settings.goxXrayTcpBridge by booleanPreference("pref_key_gox_xray_tcp_bridge", false)
