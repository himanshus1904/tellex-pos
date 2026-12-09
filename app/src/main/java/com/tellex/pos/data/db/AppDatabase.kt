package com.tellex.pos.data.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        RestaurantProfile::class, PosSettings::class, User::class, DeliveryPerson::class, Printer::class,
        Kitchen::class, Category::class, MenuItem::class, TableArea::class, DiningTable::class,
        WorkPeriod::class, PosOrder::class, OrderItem::class, Kot::class, Bill::class, BillOrder::class,
        Payment::class, Customer::class, WalletTxn::class, ExpenseHead::class, ExpenseVoucher::class,
        StockTxn::class, LedgerEntry::class, AuditLog::class, PrintJob::class, NumberSequence::class,
        LicenseState::class, PairedDevice::class,
        IntegrationConfig::class, MessageEventConfig::class, MessageTemplate::class, OutboxMessage::class,
        SyncLog::class, SyncState::class, SettlementCycle::class, RateCard::class, PayoutReceipt::class,
        ItemVariant::class, AddonGroup::class, Addon::class, ItemAddonGroup::class,
        OnlineOrder::class, OnlineAction::class,
    ],
    version = 6,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), // v1.1: license_state (new table only, no data changes)
        AutoMigration(from = 2, to = 3), // v1.2: paired_devices; kitchen screen status; bill request; per-kitchen print/screen
        AutoMigration(from = 3, to = 4), // v1.3: messaging; customer consent; cloud-sync log/state + stable uuids; payouts; variants & add-ons
        AutoMigration(from = 4, to = 5), // v2.1: Zomato / Swiggy orders through the cloud (online_orders, online_actions, orders.onlineOrderId)
        AutoMigration(from = 5, to = 6), // v2.3: dashboard targets (pos_settings), cloud add-ons (sync_state.addons)
    ],
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun settings(): SettingsDao
    abstract fun users(): UserDao
    abstract fun masters(): MasterDao
    abstract fun orders(): OrderDao
    abstract fun bills(): BillDao
    abstract fun customers(): CustomerDao
    abstract fun expenses(): ExpenseDao
    abstract fun stock(): StockDao
    abstract fun ledger(): LedgerDao
    abstract fun audit(): AuditDao
    abstract fun prints(): PrintDao
    abstract fun sequences(): SequenceDao
    abstract fun workPeriods(): WorkPeriodDao
    abstract fun license(): LicenseDao
    abstract fun devices(): DeviceDao
    abstract fun messaging(): MessagingDao
    abstract fun sync(): SyncDao
    abstract fun payouts(): PayoutDao
    abstract fun options(): OptionDao
    abstract fun online(): OnlineDao

    companion object {
        const val NAME = "tellex.db"
        const val VERSION = 6

        /** Room identity hash -> schema version, for every OLDER schema (see app/schemas). Lets restore accept old backups. */
        val OLDER_SCHEMAS: Map<String, Int> = mapOf(
            "021c43be897b9e1d568cd4274593e21d" to 1,
            "eb15fd51b04cf918a1544e5b01af031a" to 2,
            "72733800760be74c4133a058bc407bc7" to 3,
            "95a57ebbd9e1be46234967bba65d6966" to 4,
            "043104e4ef2bf082bdd3c402eee48c6c" to 5,
        )

        /**
         * Tables that belong to this device and are never replaced by a restore.
         * message_outbox: a restored backup must never re-send old bills or alerts.
         * sync_log / sync_state: the cloud link belongs to this device; a restore starts a fresh comparison.
         */
        val DEVICE_ONLY_TABLES = setOf("license_state", "paired_devices", "message_outbox", "sync_log", "sync_state")
    }
}
