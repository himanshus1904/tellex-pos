package com.tellex.pos.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface SettingsDao {
    @Query("SELECT * FROM restaurant_profile WHERE id = 1") fun profileFlow(): Flow<RestaurantProfile?>
    @Query("SELECT * FROM restaurant_profile WHERE id = 1") suspend fun profile(): RestaurantProfile?
    @Upsert suspend fun upsertProfile(p: RestaurantProfile)
    @Query("SELECT * FROM pos_settings WHERE id = 1") fun posFlow(): Flow<PosSettings?>
    @Query("SELECT * FROM pos_settings WHERE id = 1") suspend fun pos(): PosSettings?
    @Upsert suspend fun upsertPos(p: PosSettings)
}

@Dao
interface UserDao {
    @Query("SELECT * FROM users WHERE active = 1 ORDER BY CASE role WHEN 'OWNER' THEN 0 WHEN 'ADMIN' THEN 1 WHEN 'CASHIER' THEN 2 ELSE 3 END, name")
    fun activeFlow(): Flow<List<User>>
    @Query("SELECT * FROM users ORDER BY active DESC, name") fun allFlow(): Flow<List<User>>
    @Query("SELECT * FROM users WHERE id = :id") suspend fun get(id: Long): User?
    @Query("SELECT COUNT(*) FROM users WHERE role = 'OWNER' AND active = 1") suspend fun ownerCount(): Int
    @Query("SELECT * FROM users WHERE active = 1 AND role IN (:roles)") suspend fun byRoles(roles: List<Role>): List<User>
    @Insert suspend fun insert(u: User): Long
    @Update suspend fun update(u: User)
    @Query("UPDATE users SET failedAttempts = :n, lockedUntil = :until WHERE id = :id") suspend fun setLock(id: Long, n: Int, until: Long)
}

@Dao
interface MasterDao {
    // Kitchens
    @Query("SELECT * FROM kitchens ORDER BY sortOrder, name") fun kitchens(): Flow<List<Kitchen>>
    @Query("SELECT * FROM kitchens WHERE id = :id") suspend fun kitchen(id: Long): Kitchen?
    @Query("SELECT * FROM kitchens ORDER BY sortOrder, name") suspend fun kitchensNow(): List<Kitchen>
    @Upsert suspend fun upsertKitchen(k: Kitchen): Long
    // Printers
    @Query("SELECT * FROM printers ORDER BY name") fun printers(): Flow<List<Printer>>
    @Query("SELECT * FROM printers WHERE id = :id") suspend fun printer(id: Long): Printer?
    @Query("SELECT * FROM printers WHERE isBillPrinter = 1 AND active = 1 LIMIT 1") suspend fun billPrinter(): Printer?
    @Upsert suspend fun upsertPrinter(p: Printer): Long
    @Query("UPDATE printers SET isBillPrinter = 0 WHERE id != :id") suspend fun clearBillPrinterExcept(id: Long)
    // Categories
    @Query("SELECT * FROM categories ORDER BY sortOrder, name") fun categories(): Flow<List<Category>>
    @Query("SELECT * FROM categories WHERE active = 1 ORDER BY sortOrder, name") fun activeCategories(): Flow<List<Category>>
    @Query("SELECT * FROM categories WHERE id = :id") suspend fun category(id: Long): Category?
    @Query("SELECT * FROM categories WHERE name = :name COLLATE NOCASE LIMIT 1") suspend fun categoryByName(name: String): Category?
    @Upsert suspend fun upsertCategory(c: Category): Long
    // Menu
    @Query("SELECT * FROM menu_items ORDER BY sortOrder, name") fun items(): Flow<List<MenuItem>>
    @Query("SELECT * FROM menu_items WHERE active = 1 ORDER BY sortOrder, name") fun activeItems(): Flow<List<MenuItem>>
    @Query("SELECT * FROM menu_items WHERE id = :id") suspend fun item(id: Long): MenuItem?
    @Query("SELECT * FROM menu_items WHERE code = :code COLLATE NOCASE LIMIT 1") suspend fun itemByCode(code: String): MenuItem?
    @Query("SELECT COUNT(*) FROM menu_items") suspend fun itemCount(): Int
    @Query("SELECT COALESCE(MAX(CAST(code AS INTEGER)), 0) FROM menu_items WHERE code GLOB '[0-9]*'") suspend fun maxNumericCode(): Long
    @Insert suspend fun insertItem(i: MenuItem): Long
    @Update suspend fun updateItem(i: MenuItem)
    @Query("UPDATE menu_items SET stockQty = stockQty + :delta, updatedAt = :now WHERE id = :id") suspend fun adjustStock(id: Long, delta: Long, now: Long)
    // Tables
    @Query("SELECT * FROM table_areas ORDER BY sortOrder, name") fun areas(): Flow<List<TableArea>>
    @Query("SELECT * FROM table_areas WHERE id = :id") suspend fun area(id: Long): TableArea?
    @Upsert suspend fun upsertArea(a: TableArea): Long
    @Query("SELECT * FROM dining_tables ORDER BY sortOrder, name") fun tables(): Flow<List<DiningTable>>
    @Query("SELECT * FROM dining_tables ORDER BY sortOrder, name") suspend fun tablesNow(): List<DiningTable>
    @Query("SELECT * FROM dining_tables WHERE id = :id") suspend fun table(id: Long): DiningTable?
    @Upsert suspend fun upsertTable(t: DiningTable): Long
    // Delivery persons
    @Query("SELECT * FROM delivery_persons ORDER BY active DESC, name") fun deliveryPersons(): Flow<List<DeliveryPerson>>
    @Upsert suspend fun upsertDeliveryPerson(d: DeliveryPerson): Long
    @Query("SELECT * FROM delivery_persons WHERE id = :id") suspend fun deliveryPerson(id: Long): DeliveryPerson?
}

@Dao
interface OrderDao {
    @Query("SELECT * FROM orders WHERE status IN ('OPEN','BILLED') ORDER BY createdAt") fun activeOrders(): Flow<List<PosOrder>>
    @Query("SELECT * FROM orders WHERE status IN ('OPEN','BILLED') ORDER BY createdAt") suspend fun activeOrdersNow(): List<PosOrder>
    @Query("SELECT * FROM orders WHERE id = :id") suspend fun get(id: Long): PosOrder?
    @Query("SELECT * FROM orders WHERE id = :id") fun flow(id: Long): Flow<PosOrder?>
    @Query("SELECT * FROM orders WHERE uuid = :uuid") suspend fun byUuid(uuid: String): PosOrder?
    @Query("SELECT * FROM orders WHERE tableId = :tableId AND status IN ('OPEN','BILLED') LIMIT 1") suspend fun activeForTable(tableId: Long): PosOrder?
    @Query("SELECT * FROM orders WHERE id IN (:ids)") suspend fun getMany(ids: List<Long>): List<PosOrder>
    @Insert suspend fun insert(o: PosOrder): Long
    @Update suspend fun update(o: PosOrder)

    @Query("SELECT * FROM order_items WHERE orderId = :orderId ORDER BY createdAt, id") fun itemsFlow(orderId: Long): Flow<List<OrderItem>>
    @Query("SELECT * FROM order_items WHERE orderId = :orderId ORDER BY createdAt, id") suspend fun items(orderId: Long): List<OrderItem>
    @Query("SELECT * FROM order_items WHERE orderId IN (:orderIds) ORDER BY createdAt, id") suspend fun itemsFor(orderIds: List<Long>): List<OrderItem>
    @Query("SELECT * FROM order_items WHERE id = :id") suspend fun item(id: Long): OrderItem?
    @Query("SELECT * FROM order_items WHERE kotId = :kotId") suspend fun itemsOfKot(kotId: Long): List<OrderItem>
    @Insert suspend fun insertItem(i: OrderItem): Long
    @Update suspend fun updateItem(i: OrderItem)
    @Query("DELETE FROM order_items WHERE id = :id AND kotId IS NULL") suspend fun deleteUnsentItem(id: Long): Int
    @Query("UPDATE order_items SET orderId = :toOrder WHERE orderId = :fromOrder") suspend fun moveAllItems(fromOrder: Long, toOrder: Long)
    @Query("UPDATE order_items SET orderId = :toOrder WHERE id IN (:itemIds)") suspend fun moveItems(itemIds: List<Long>, toOrder: Long)
    @Query("UPDATE kots SET orderId = :toOrder WHERE orderId = :fromOrder") suspend fun moveAllKots(fromOrder: Long, toOrder: Long)

    /** Running amount per active order (non-cancelled, non-NC items incl. unsent). */
    @Query("""SELECT o.id AS orderId, COALESCE(SUM(CASE WHEN i.status='ACTIVE' AND i.isNc=0 THEN i.unitPrice*i.qty ELSE 0 END),0) AS amount,
              COUNT(CASE WHEN i.status='ACTIVE' THEN 1 END) AS itemCount,
              COUNT(CASE WHEN i.status='ACTIVE' AND i.kotId IS NULL THEN 1 END) AS unsentCount
              FROM orders o LEFT JOIN order_items i ON i.orderId = o.id
              WHERE o.status IN ('OPEN','BILLED') GROUP BY o.id""")
    fun runningTotals(): Flow<List<OrderTotalRow>>

    // KOTs
    @Insert suspend fun insertKot(k: Kot): Long
    @Update suspend fun updateKot(k: Kot)
    @Query("SELECT * FROM kots WHERE id = :id") suspend fun kot(id: Long): Kot?
    @Query("SELECT * FROM kots WHERE uuid = :uuid") suspend fun kotByUuid(uuid: String): Kot?
    @Query("SELECT * FROM kots WHERE orderId = :orderId ORDER BY createdAt") fun kotsFlow(orderId: Long): Flow<List<Kot>>
    @Query("SELECT * FROM kots WHERE orderId IN (:orderIds) ORDER BY createdAt") suspend fun kotsFor(orderIds: List<Long>): List<Kot>

    /** KOTs the kitchen still has to deal with: today's, not cancelled, not served, order still running. */
    @Query("""SELECT k.* FROM kots k JOIN orders o ON o.id = k.orderId
              WHERE k.workPeriodId = :wp AND k.status = 'ACTIVE' AND k.kitchenStatus != 'SERVED' AND o.status IN ('OPEN','BILLED')
              ORDER BY k.createdAt""")
    suspend fun kitchenQueue(wp: Long): List<Kot>
    @Query("SELECT * FROM order_items WHERE kotId IN (:kotIds) ORDER BY id") suspend fun itemsOfKots(kotIds: List<Long>): List<OrderItem>
}

data class OrderTotalRow(val orderId: Long, val amount: Long, val itemCount: Int, val unsentCount: Int)

@Dao
interface BillDao {
    @Insert suspend fun insert(b: Bill): Long
    @Update suspend fun update(b: Bill)
    @Query("SELECT * FROM bills WHERE id = :id") suspend fun get(id: Long): Bill?
    @Query("SELECT * FROM bills WHERE id = :id") fun flow(id: Long): Flow<Bill?>
    @Query("SELECT * FROM bills WHERE uuid = :uuid") suspend fun byUuid(uuid: String): Bill?
    @Insert suspend fun insertBillOrder(bo: BillOrder)
    @Query("SELECT orderId FROM bill_orders WHERE billId = :billId") suspend fun orderIds(billId: Long): List<Long>
    @Insert suspend fun insertPayment(p: Payment): Long
    @Query("SELECT * FROM payments WHERE billId = :billId ORDER BY createdAt") suspend fun payments(billId: Long): List<Payment>
    @Query("SELECT * FROM payments WHERE billId = :billId ORDER BY createdAt") fun paymentsFlow(billId: Long): Flow<List<Payment>>

    @Query("""SELECT * FROM bills WHERE createdAt BETWEEN :from AND :to
              AND (:status IS NULL OR status = :status)
              AND (:q = '' OR billLabel LIKE '%' || :q || '%' OR customerName LIKE '%' || :q || '%' OR customerPhone LIKE '%' || :q || '%' OR tableLabel LIKE '%' || :q || '%')
              ORDER BY createdAt DESC LIMIT 500""")
    fun search(from: Long, to: Long, status: BillStatus?, q: String): Flow<List<Bill>>

    @Query("SELECT * FROM bills WHERE status = 'UNPAID' ORDER BY createdAt DESC") fun unpaid(): Flow<List<Bill>>
}

@Dao
interface CustomerDao {
    @Query("SELECT * FROM customers WHERE active = 1 AND (:q = '' OR name LIKE '%' || :q || '%' OR phone LIKE '%' || :q || '%') ORDER BY name LIMIT 200")
    fun search(q: String): Flow<List<Customer>>
    @Query("SELECT * FROM customers WHERE id = :id") suspend fun get(id: Long): Customer?
    @Query("SELECT * FROM customers WHERE id = :id") fun flow(id: Long): Flow<Customer?>
    @Query("SELECT * FROM customers WHERE phone = :phone LIMIT 1") suspend fun byPhone(phone: String): Customer?
    @Insert suspend fun insert(c: Customer): Long
    @Update suspend fun update(c: Customer)
    @Query("UPDATE customers SET outstanding = outstanding + :delta WHERE id = :id") suspend fun addOutstanding(id: Long, delta: Long)
    @Query("UPDATE customers SET walletBalance = walletBalance + :delta WHERE id = :id") suspend fun addWallet(id: Long, delta: Long)
    @Insert suspend fun insertWalletTxn(t: WalletTxn): Long
    @Query("SELECT * FROM customers WHERE outstanding != 0 ORDER BY outstanding DESC") fun withOutstanding(): Flow<List<Customer>>
    @Query("SELECT * FROM wallet_txns WHERE customerId = :id ORDER BY createdAt DESC LIMIT 300") fun walletTxns(id: Long): Flow<List<WalletTxn>>
}

@Dao
interface ExpenseDao {
    @Query("SELECT * FROM expense_heads ORDER BY active DESC, name") fun heads(): Flow<List<ExpenseHead>>
    @Upsert suspend fun upsertHead(h: ExpenseHead): Long
    @Query("SELECT * FROM expense_heads WHERE id = :id") suspend fun head(id: Long): ExpenseHead?
    @Insert suspend fun insertVoucher(v: ExpenseVoucher): Long
    @Update suspend fun updateVoucher(v: ExpenseVoucher)
    @Query("SELECT * FROM expense_vouchers WHERE id = :id") suspend fun voucher(id: Long): ExpenseVoucher?
    @Query("SELECT * FROM expense_vouchers WHERE deleted = 0 AND date BETWEEN :from AND :to ORDER BY date DESC, id DESC") fun vouchers(from: Long, to: Long): Flow<List<ExpenseVoucher>>
}

@Dao
interface StockDao {
    @Insert suspend fun insert(t: StockTxn): Long
    @Query("SELECT * FROM stock_txns WHERE menuItemId = :itemId ORDER BY createdAt DESC LIMIT 200") fun forItem(itemId: Long): Flow<List<StockTxn>>
}

@Dao
interface LedgerDao {
    @Insert suspend fun insertAll(e: List<LedgerEntry>)
    @Query("SELECT * FROM ledger_entries WHERE account = :account AND date BETWEEN :from AND :to ORDER BY date, id") suspend fun forAccount(account: String, from: Long, to: Long): List<LedgerEntry>
    @Query("SELECT COALESCE(SUM(debit) - SUM(credit), 0) FROM ledger_entries WHERE account = :account AND date < :before") suspend fun balanceBefore(account: String, before: Long): Long
    @Query("SELECT * FROM ledger_entries WHERE date BETWEEN :from AND :to ORDER BY date, id") suspend fun between(from: Long, to: Long): List<LedgerEntry>
    @Query("SELECT DISTINCT account FROM ledger_entries ORDER BY account") suspend fun accounts(): List<String>
    @Query("SELECT COALESCE(SUM(debit),0) - COALESCE(SUM(credit),0) FROM ledger_entries") suspend fun imbalance(): Long
    @Query("SELECT * FROM ledger_entries WHERE refType = :refType AND refId = :refId ORDER BY id") suspend fun byRef(refType: String, refId: Long): List<LedgerEntry>
}

@Dao
interface AuditDao {
    @Insert suspend fun insert(a: AuditLog): Long
    @Query("SELECT * FROM audit_log ORDER BY at DESC LIMIT :limit") fun recent(limit: Int): Flow<List<AuditLog>>
    @Query("SELECT * FROM audit_log WHERE at BETWEEN :from AND :to ORDER BY at DESC") suspend fun between(from: Long, to: Long): List<AuditLog>
}

@Dao
interface PrintDao {
    @Insert suspend fun insert(j: PrintJob): Long
    @Update suspend fun update(j: PrintJob)
    @Query("SELECT * FROM print_jobs WHERE id = :id") suspend fun get(id: Long): PrintJob?
    @Query("SELECT * FROM print_jobs WHERE status = 'PENDING' ORDER BY createdAt, id") suspend fun pending(): List<PrintJob>
    @Query("SELECT * FROM print_jobs WHERE status = 'FAILED' ORDER BY createdAt DESC") fun failed(): Flow<List<PrintJob>>
    @Query("UPDATE print_jobs SET status = 'PENDING', attempts = 0 WHERE status = 'FAILED'") suspend fun retryAllFailed()
    @Query("DELETE FROM print_jobs WHERE status = 'DONE' AND createdAt < :before") suspend fun purgeDone(before: Long)
    @Query("DELETE FROM print_jobs WHERE id = :id") suspend fun delete(id: Long)
}

@Dao
interface SequenceDao {
    @Query("SELECT * FROM number_sequences WHERE name = :name") suspend fun get(name: String): NumberSequence?
    @Upsert suspend fun upsert(s: NumberSequence)
}

@Dao
interface WorkPeriodDao {
    @Query("SELECT * FROM work_periods WHERE closedAt IS NULL ORDER BY openedAt DESC LIMIT 1") fun currentFlow(): Flow<WorkPeriod?>
    @Query("SELECT * FROM work_periods WHERE closedAt IS NULL ORDER BY openedAt DESC LIMIT 1") suspend fun current(): WorkPeriod?
    @Query("SELECT * FROM work_periods WHERE id = :id") suspend fun get(id: Long): WorkPeriod?
    @Query("SELECT * FROM work_periods ORDER BY openedAt DESC LIMIT 60") fun recent(): Flow<List<WorkPeriod>>
    @Insert suspend fun insert(w: WorkPeriod): Long
    @Update suspend fun update(w: WorkPeriod)
}

@Dao
interface LicenseDao {
    @Query("SELECT * FROM license_state WHERE id = 1") fun flow(): Flow<LicenseState?>
    @Query("SELECT * FROM license_state WHERE id = 1") suspend fun get(): LicenseState?
    @Insert(onConflict = androidx.room.OnConflictStrategy.IGNORE) suspend fun insertIfMissing(s: LicenseState)
    @Update suspend fun update(s: LicenseState)
    @Query("UPDATE license_state SET lastSeenAt = :t WHERE id = 1 AND lastSeenAt < :t") suspend fun bumpSeen(t: Long)
}

@Dao
interface DeviceDao {
    @Query("SELECT * FROM paired_devices WHERE revoked = 0 ORDER BY createdAt DESC") fun activeFlow(): Flow<List<PairedDevice>>
    @Query("SELECT * FROM paired_devices WHERE tokenHash = :h AND revoked = 0") suspend fun byTokenHash(h: String): PairedDevice?
    @Query("SELECT * FROM paired_devices WHERE id = :id AND revoked = 0") suspend fun active(id: Long): PairedDevice?
    @Insert suspend fun insert(d: PairedDevice): Long
    @Query("UPDATE paired_devices SET lastSeenAt = :at, lastIp = :ip WHERE id = :id") suspend fun seen(id: Long, at: Long, ip: String)
    /** Atomically accepts [counter] only if it is newer than the last one (replay protection). */
    @Query("UPDATE paired_devices SET lastCounter = :counter WHERE id = :id AND lastCounter < :counter AND revoked = 0") suspend fun advanceCounter(id: Long, counter: Long): Int
    @Query("UPDATE paired_devices SET revoked = 1 WHERE id = :id") suspend fun revoke(id: Long)
    @Query("UPDATE paired_devices SET keyEnc = :keyEnc WHERE id = :id") suspend fun setKey(id: Long, keyEnc: String)
}
