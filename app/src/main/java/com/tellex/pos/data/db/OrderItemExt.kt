package com.tellex.pos.data.db

import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }

/** "Pizza (Large)" — item name with its chosen size. */
val OrderItem.fullName: String get() = if (variantName.isBlank()) name else "$name ($variantName)"

fun OrderItem.addons(): List<AddonPick> =
    if (addonsJson.isBlank() || addonsJson == "[]") emptyList() else runCatching { json.decodeFromString<List<AddonPick>>(addonsJson) }.getOrDefault(emptyList())

/** "+ Cheese, + Olives" (empty when none). */
val OrderItem.addonsText: String get() = addons().joinToString(", ") { "+ ${it.name}" }

val OrderItem.addonsTextHi: String get() = addons().joinToString(", ") { "+ ${it.nameHi.ifBlank { it.name }}" }
