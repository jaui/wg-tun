package com.github.jaui.wgtun.ui

// Test tags, so UI tests can address elements unambiguously -- several of them legitimately hold
// the same text (both ports default to 51820, every tunnel row has a switch).

// -- tunnel list ------------------------------------------------------------------------
internal const val TAG_TUNNEL_LIST = "list:tunnels"
internal const val TAG_EMPTY_STATE = "list:empty"
internal const val TAG_ADD_FAB = "action:add"
internal const val TAG_OVERFLOW = "action:overflow"
internal const val TAG_SELECT_ALL = "action:selectAll"
internal const val TAG_DELETE_SELECTED = "action:deleteSelected"
internal const val TAG_EXPORT_SELECTED = "action:exportSelected"
internal const val TAG_EXPORT_ALL = "action:exportAll"

/** Suffixed with the profile id, so one row can be told from another. */
internal fun tagTunnelRow(id: Long) = "row:tunnel:$id"
internal fun tagTunnelSwitch(id: Long) = "switch:tunnel:$id"

// -- settings ---------------------------------------------------------------------------
internal const val TAG_BLOCK_ON_FAILURE = "switch:blockOnFailure"

// -- add sheet --------------------------------------------------------------------------
internal const val TAG_SHEET_FROM_FILE = "sheet:fromFile"
internal const val TAG_SHEET_FROM_QR = "sheet:fromQr"
internal const val TAG_SHEET_EMPTY = "sheet:empty"

// -- detail -----------------------------------------------------------------------------
internal const val TAG_DETAIL_EDIT = "action:edit"
internal const val TAG_DETAIL_QR = "action:showQr"
internal const val TAG_DETAIL_EXPORT = "action:exportOne"
internal const val TAG_DETAIL_DELETE = "action:deleteOne"
internal const val TAG_QR_IMAGE = "image:qr"
internal const val TAG_RAW_CONFIG_REVEAL = "action:revealWgConfig"
internal const val TAG_PEER_HANDSHAKE = "label:peerHandshake"
internal const val TAG_PEER_TRANSFER = "label:peerTransfer"
internal const val TAG_DETAIL_CONFIG_REVEAL = "action:revealDetailConfig"
internal const val TAG_DETAIL_STATUS = "label:detailStatus"
internal const val TAG_DETAIL_CONFIG = "label:detailConfig"

// -- editor -----------------------------------------------------------------------------
internal const val TAG_SAVE = "action:save"
internal const val TAG_PROFILE_NAME = "field:profileName"
internal const val TAG_SERVER_URL = "field:serverUrl"
internal const val TAG_PATH_PREFIX = "field:pathPrefix"
internal const val TAG_HTTP_PROXY = "field:httpProxy"
internal const val TAG_LOG_LINES = "log:lines"
internal const val TAG_LOCAL_PORT = "field:localPort"
internal const val TAG_REMOTE_PORT = "field:remotePort"
internal const val TAG_REMOTE_HOST = "field:remoteHost"
internal const val TAG_WG_CONFIG = "field:wgConfig"
internal const val TAG_MTU = "field:mtu"
internal const val TAG_TUNNEL_NAME = "field:tunnelName"
internal const val TAG_PRIVATE_KEY = "field:privateKey"
internal const val TAG_GENERATE_KEY = "action:generateKey"
internal const val TAG_ADDRESSES = "field:addresses"
internal const val TAG_DNS = "field:dns"
internal const val TAG_PEER_PUBLIC_KEY = "field:peerPublicKey"
internal const val TAG_PEER_ENDPOINT = "field:peerEndpoint"
internal const val TAG_PEER_ALLOWED_IPS = "field:peerAllowedIps"
internal const val TAG_ADD_PEER = "action:addPeer"
internal const val TAG_TLS_VERIFY = "switch:tlsVerify"
internal const val TAG_TUNNEL_ENABLED = "switch:tunnelEnabled"
