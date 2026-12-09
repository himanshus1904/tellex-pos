package com.tellex.pos.domain

import com.tellex.pos.data.db.User
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * "Who is doing this, from which device" for work that arrives over the network (waiter phone, counter PC,
 * kitchen screen). Repositories read it through [Session.requireUser] / [com.tellex.pos.data.repo.AuthRepository.authorize],
 * so remote actions get exactly the same permission checks and audit trail as taps on the main device.
 * [user] is null for paired screens that act without a staff login (e.g. the kitchen marking a KOT ready).
 */
class ActorElement(val user: User?, val device: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActorElement>
}
