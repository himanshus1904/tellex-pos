package com.tellex.pos.cloudproto

import kotlinx.serialization.Serializable

/*
 * v3.0 cloud-first: device registration, staff PIN sessions and manager approvals. Shared by the Android app and the
 * cloud. Add fields only with defaults; never rename or remove.
 */

/** Kinds of registered device. MAIN is the old single tablet (sync era). */
object DeviceKinds {
    const val COUNTER = "COUNTER"; const val WAITER = "WAITER"; const val KITCHEN = "KITCHEN"; const val DISPLAY = "DISPLAY"
    const val PRINTER = "PRINTER"; const val POS_WEB = "POS_WEB"; const val MAIN = "MAIN"
    val ALL = listOf(COUNTER, WAITER, KITCHEN, DISPLAY, PRINTER, POS_WEB)
    /** Devices where staff sign in with a PIN; the others work on the device token alone. */
    val STAFF_LOGIN = setOf(COUNTER, WAITER, POS_WEB, MAIN)
    fun prefix(kind: String) = when (kind) { COUNTER -> "C"; WAITER -> "W"; KITCHEN -> "K"; DISPLAY -> "D"; PRINTER -> "P"; POS_WEB -> "B"; else -> "M" }
}

@Serializable class DeviceCodeReq(val kind: String, val name: String = "")
/** [code] is shown as XXXX-XXXX; [appLink] goes in the QR for the app, [webLink] opens the browser POS. */
@Serializable class DeviceCodeRes(val code: String, val appLink: String, val webLink: String, val expiresAt: Long, val kind: String)
@Serializable class DeviceRegisterReq(val code: String, val name: String = "", val platform: String = "", val appVersion: String = "")
@Serializable class DeviceRegisterRes(val deviceId: String, val token: String, val kind: String, val label: String, val outletId: String, val outletName: String,
    val businessId: String, val businessName: String, val server: String)

@Serializable class Entitlement(val usable: Boolean, val reason: String = "", val status: String = "", val plan: String = "", val planExpires: String? = null,
    val addons: List<String> = emptyList())
/** What a registered device needs on start and on every reconnect. [server] is the address to use from now on (domain moves). */
@Serializable class DeviceHelloV2(val deviceId: String, val kind: String, val label: String, val name: String, val outletId: String, val outletName: String,
    val businessId: String, val businessName: String, val entitlement: Entitlement, val serverTime: Long, val server: String = "", val timezone: String = "Asia/Kolkata",
    val idleLockMinutes: Int = 10, val offlineLimitHours: Int = 72, val staff: StaffBrief? = null, val perms: List<String> = emptyList(),
    /** The restaurant's colour set; null = the DineX default. */
    val theme: ThemeTokens? = null)

@Serializable class StaffBrief(val id: String, val name: String, val role: String)
@Serializable class StaffLoginReq(val staffId: String, val pin: String)
@Serializable class StaffLoginRes(val token: String, val staff: StaffBrief, val perms: List<String>, val idleMinutes: Int)
@Serializable class ApproveReq(val approverId: String, val pin: String, val perm: String)
@Serializable class ApproveRes(val approval: String, val approver: String)
@Serializable class DeviceRow(val id: String, val kind: String, val label: String, val name: String, val platform: String, val appVersion: String,
    val registeredAt: Long, val lastSeen: Long?, val active: Boolean, val pendingOffline: Int = 0,
    /** Print helper: the printers installed on its computer, as Windows names them. */
    val printers: List<String> = emptyList())
/** Print helper → cloud: the printers installed on the computer (sent on start and when they change). */
@Serializable class StationPrintersReq(val names: List<String>)

/** Website: staff list and edit. [pin] null keeps the current PIN. */
@Serializable class StaffDto(val id: String, val name: String, val phone: String, val role: String, val active: Boolean, val allOutlets: Boolean,
    val outlets: List<String>, val hasPin: Boolean, val locked: Boolean, val linkedAccount: Boolean = false)
@Serializable class StaffReq(val id: String? = null, val name: String, val phone: String = "", val role: String, val pin: String? = null,
    val active: Boolean = true, val allOutlets: Boolean = true, val outlets: List<String> = emptyList())
