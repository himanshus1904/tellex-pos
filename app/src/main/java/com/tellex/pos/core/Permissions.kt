package com.tellex.pos.core

// Shared by the Android app and the cloud (cloud/build.gradle.kts compiles core/): one permission matrix everywhere.


/** Staff roles on a device. Stored by name in the device database and the cloud. */
enum class Role { OWNER, ADMIN, CASHIER, WAITER }

enum class Perm(val label: L) {
    TAKE_ORDER(L("Take orders", "ऑर्डर लेना")),
    BILL_AND_PAY(L("Billing and payment", "बिल और भुगतान")),
    CANCEL_ITEM(L("Cancel item after KOT", "KOT के बाद आइटम रद्द")),
    NC_KOT(L("Non-chargeable KOT", "फ्री (NC) KOT")),
    HIGH_DISCOUNT(L("Discount above limit", "सीमा से ज़्यादा छूट")),
    VOID_BILL(L("Delete / void bill", "बिल रद्द करना")),
    DELETE_KOT(L("Delete KOT", "KOT हटाना")),
    MOVE_TABLE(L("Move / merge tables", "टेबल बदलना / जोड़ना")),
    MANAGE_MASTERS(L("Menu, tables, staff, settings", "मेनू, टेबल, स्टाफ, सेटिंग")),
    VIEW_REPORTS(L("View all reports", "सभी रिपोर्ट देखना")),
    MANAGE_DAY(L("Start / end day", "दिन शुरू / बंद करना")),
    CUSTOMERS(L("Customers and credit", "ग्राहक और उधार")),
    EXPENSES(L("Expenses", "खर्च")),
    EDIT_EXPENSE(L("Edit / delete expense", "खर्च बदलना / हटाना")),
    STOCK(L("Stock entry", "स्टॉक एंट्री")),
    COMPANY_SETTINGS(L("Company, GST, backup restore, purge", "कंपनी, GST, बैकअप रिस्टोर, डेटा हटाना")),
    CREDIT_OVER_LIMIT(L("Credit above limit", "सीमा से ज़्यादा उधार")),
    MANAGE_MESSAGING(L("Messaging connections and templates", "मैसेजिंग कनेक्शन और टेम्पलेट")),
    RECORD_PAYOUT(L("Record Swiggy / Zomato payouts", "Swiggy / Zomato भुगतान दर्ज करना")),
    MANAGE_CLOUD(L("Cloud: turn on/off, restore", "क्लाउड: चालू/बंद, रिस्टोर")),
    ACCEPT_ONLINE_ORDER(L("Accept Zomato / Swiggy orders", "Zomato / Swiggy ऑर्डर स्वीकार करना")),
    REJECT_ONLINE_ORDER(L("Reject Zomato / Swiggy orders, pause the online store", "Zomato / Swiggy ऑर्डर अस्वीकार करना, ऑनलाइन स्टोर रोकना")),
}

object Permissions {
    private val cashier = setOf(Perm.TAKE_ORDER, Perm.BILL_AND_PAY, Perm.MANAGE_DAY, Perm.CUSTOMERS, Perm.EXPENSES, Perm.MOVE_TABLE, Perm.ACCEPT_ONLINE_ORDER)
    private val waiter = setOf(Perm.TAKE_ORDER)
    private val adminDenied = setOf(Perm.COMPANY_SETTINGS, Perm.MANAGE_CLOUD)

    fun has(role: Role, perm: Perm, ownerOnlyVoid: Boolean = true): Boolean = when (role) {
        Role.OWNER -> true
        Role.ADMIN -> perm !in adminDenied && !(ownerOnlyVoid && (perm == Perm.VOID_BILL || perm == Perm.DELETE_KOT))
        Role.CASHIER -> perm in cashier
        Role.WAITER -> perm in waiter
    }

    /** Roles that may approve (override) a given permission for someone else. */
    fun approverRoles(perm: Perm, ownerOnlyVoid: Boolean): List<Role> =
        Role.entries.filter { it != Role.CASHIER && it != Role.WAITER && has(it, perm, ownerOnlyVoid) }
}

fun Role.label(): L = when (this) {
    Role.OWNER -> L("Owner", "मालिक")
    Role.ADMIN -> L("Manager", "मैनेजर")
    Role.CASHIER -> L("Cashier", "कैशियर")
    Role.WAITER -> L("Waiter", "वेटर")
}
