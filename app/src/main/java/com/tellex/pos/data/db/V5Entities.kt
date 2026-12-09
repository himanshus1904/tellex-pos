package com.tellex.pos.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * A Zomato / Swiggy order received through Tellex Cloud, mirrored on the main device so every screen can ring
 * and act on it. [json] is the cloud's [com.tellex.pos.cloudproto.AggOrderDto]. [orderId] is our own order once accepted.
 */
@Entity(tableName = "online_orders", indices = [Index(value = ["cloudId"], unique = true), Index("state"), Index("receivedAt")])
data class OnlineOrder(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cloudId: Long,
    val platform: String,
    val externalId: String,
    val state: String,
    val json: String,
    val total: Long,
    val receivedAt: Long,
    val acceptBy: Long? = null,
    val orderId: Long? = null,
    val actedBy: String = "",
    val updatedAt: Long,
    /** A problem that needs a person (e.g. "Start the day to make the KOT"). */
    val issue: String = "",
    @ColumnInfo(defaultValue = "") val uuid: String = java.util.UUID.randomUUID().toString(),
)

/** Accept / reject / ready waiting to reach the cloud (and from there the platform). */
@Entity(tableName = "online_actions", indices = [Index(value = ["requestId"], unique = true), Index("status")])
data class OnlineAction(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cloudId: Long,
    val action: String,
    val prepMinutes: Int = 0,
    val reason: String = "",
    val actor: String,
    val requestId: String,
    val status: String = "PENDING",
    val attempts: Int = 0,
    val lastError: String = "",
    val createdAt: Long,
)

@Dao
interface OnlineDao {
    @Query("SELECT * FROM online_orders WHERE receivedAt > :since OR state IN ('NEW','ACCEPTED','READY') ORDER BY receivedAt DESC LIMIT 200")
    fun recentFlow(since: Long): Flow<List<OnlineOrder>>
    @Query("SELECT * FROM online_orders WHERE receivedAt > :since OR state IN ('NEW','ACCEPTED','READY') ORDER BY receivedAt DESC LIMIT 200")
    suspend fun recent(since: Long): List<OnlineOrder>
    @Query("SELECT COUNT(*) FROM online_orders WHERE state = 'NEW'") fun newCountFlow(): Flow<Int>
    @Query("SELECT * FROM online_orders WHERE cloudId = :cloudId") suspend fun byCloudId(cloudId: Long): OnlineOrder?
    @Query("SELECT * FROM online_orders WHERE id = :id") suspend fun get(id: Long): OnlineOrder?
    @Query("SELECT * FROM online_orders WHERE orderId IS NULL AND state IN ('ACCEPTED','READY','DISPATCHED','COMPLETED')") suspend fun acceptedWithoutOrder(): List<OnlineOrder>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(o: OnlineOrder): Long
    @Update suspend fun update(o: OnlineOrder)

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun enqueue(a: OnlineAction): Long
    @Query("SELECT * FROM online_actions WHERE status = 'PENDING' ORDER BY id LIMIT 50") suspend fun pendingActions(): List<OnlineAction>
    @Query("SELECT COUNT(*) FROM online_actions WHERE status = 'PENDING'") fun pendingActionsFlow(): Flow<Int>
    @Update suspend fun updateAction(a: OnlineAction)
}
