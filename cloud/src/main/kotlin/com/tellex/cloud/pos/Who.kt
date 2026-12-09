package com.tellex.cloud.pos

import com.tellex.cloud.Actor
import com.tellex.cloud.Db
import com.tellex.cloud.Devices
import com.tellex.cloud.Me
import com.tellex.cloud.Roles
import com.tellex.cloud.Scope
import com.tellex.cloud.StaffCtx
import com.tellex.cloud.Tenancy
import com.tellex.cloud.Tx
import com.tellex.cloud.denied
import com.tellex.cloud.uuid
import com.tellex.pos.core.Perm
import com.tellex.pos.core.Permissions
import com.tellex.pos.core.Role
import java.util.UUID

/**
 * Who is doing a back-office action at one outlet: a staff member signed in with their PIN on a registered device, or
 * an owner / manager / accountant signed in to the website. Both are checked against the same permission matrix.
 */
sealed interface Who {
    val outletId: UUID
    val businessId: UUID
    val scope: Scope
    val actor: Actor
    /** The staff profile, when there is one (always on a device; on the website only if the account has a PIN profile). */
    val staffId: UUID?
    /** The website account, when the action came from the website. */
    val accountId: UUID?
    val name: String
    fun has(p: Perm): Boolean

    class OnDevice(val c: StaffCtx) : Who {
        override val outletId get() = c.dev.outletId
        override val businessId get() = c.dev.businessId
        override val scope get() = c.scope
        override val actor get() = c.actor
        override val staffId: UUID get() = c.staffId
        override val accountId: UUID? get() = null
        override val name get() = c.name
        override fun has(p: Perm) = c.has(p)
    }

    class OnWeb(
        val me: Me, override val outletId: UUID, override val businessId: UUID, val role: String,
        override val staffId: UUID?, private val ip: String,
    ) : Who {
        override val scope get() = me.webScope
        override val actor get() = Actor(accountId = me.id, staffId = staffId, businessId = businessId, outletId = outletId, name = me.name, ip = ip)
        override val accountId: UUID get() = me.id
        override val name get() = me.name
        override fun has(p: Perm) = webHas(role, p)
    }

    companion object {
        private val ACCOUNTANT = setOf(Perm.VIEW_REPORTS, Perm.CUSTOMERS, Perm.EXPENSES, Perm.EDIT_EXPENSE, Perm.STOCK, Perm.RECORD_PAYOUT)

        /** Website roles on the POS matrix: OWNER = owner, MANAGER = manager (void/delete KOT stay owner-only), ACCOUNTANT = money work. */
        fun webHas(role: String, p: Perm): Boolean = when (role) {
            "OWNER" -> true
            "MANAGER" -> Permissions.has(Role.ADMIN, p, ownerOnlyVoid = true)
            "ACCOUNTANT" -> p in ACCOUNTANT
            else -> false
        }

        /** The website caller at [outlet]. Tellex support (read-only) is refused here: every use of [Who] can change data. */
        suspend fun web(db: Db, tenancy: Tenancy, me: Me, outlet: UUID, ip: String): OnWeb = db.tx(me.webScope) {
            val (role, business) = with(tenancy) { requireOutlet(me, outlet, *Roles.WEB.toTypedArray()) }
            val staff = one("SELECT id FROM staff WHERE business_id = ? AND account_id = ? AND active", business, me.id) { it.uuid("id") }
            OnWeb(me, outlet, business, role, staff, ip)
        }

        /** A website reader at [outlet] (Tellex support allowed, audited by [Tenancy.requireOutlet]). */
        suspend fun webReader(db: Db, tenancy: Tenancy, me: Me, outlet: UUID, ip: String): OnWeb = db.tx(me.webScope) {
            val (role, business) = with(tenancy) { requireOutlet(me, outlet) }
            OnWeb(me, outlet, business, role, null, ip)
        }
    }
}

/**
 * Inside the business transaction: [who] may do [perm], or (on a device) [approval] is a valid manager approval.
 * Website users never use approvals: their role either allows the action or it does not.
 */
internal fun Tx.authorize(devices: Devices, who: Who, perm: Perm, approval: String? = null): Pair<UUID, String>? = when (who) {
    is Who.OnDevice -> with(devices) { authorize(who.c, perm, approval) }
    is Who.OnWeb -> if (who.has(perm)) null else throw denied("${perm.label.en}: your role (${who.role}) cannot do this.")
}

/** Reading needs only that the caller can see the outlet; [perm] narrows it (e.g. reports). */
internal fun Who.requireRead(perm: Perm? = null) {
    if (perm != null && this is Who.OnWeb && role == Roles.SUPPORT) return
    if (perm != null && !has(perm)) throw denied("${perm.label.en}: your role cannot see this.")
}

internal fun Tx.posAudit(who: Who, action: String, entity: String, entityId: Any, details: String = "", approver: Pair<UUID, String>? = null) =
    posAudit(who.actor, action, entity, entityId, details, approver)
