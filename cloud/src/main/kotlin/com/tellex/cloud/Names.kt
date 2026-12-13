package com.tellex.cloud

import io.ktor.server.request.ApplicationRequest
import io.ktor.server.request.header

/**
 * Names that changed with the DineX rename: settings (TELLEX_* -> DINEX_*), request headers (X-Tellex* -> X-DineX*)
 * and cookies (tlx_* -> dx_*). DineX sends and documents the new names. The old ones are still accepted, for good, so
 * a server whose settings were made before the rename, a browser that is already signed in, and a webhook already
 * configured at Zomato, Swiggy or an SMS provider keep working without anyone touching them.
 */
object Env {
    private const val NEW = "DINEX_"
    private const val OLD = "TELLEX_"

    /** [e] with every DINEX_x also answering to its old name TELLEX_x. A DINEX_ value that is set and not empty wins. */
    fun normalize(e: Map<String, String>): Map<String, String> {
        val out = HashMap(e)
        e.forEach { (k, v) ->
            if (k.startsWith(OLD)) {
                val n = NEW + k.removePrefix(OLD)
                if (out[n].isNullOrEmpty()) out[n] = v
            }
        }
        return out
    }

    /** The process environment, with the old names still understood. */
    val all: Map<String, String> by lazy { normalize(System.getenv()) }

    /** A setting by its DINEX_ name (the old TELLEX_ name answers too). */
    fun get(name: String): String? = all[name]
}

/** A DineX header (`suffix` "" for X-DineX, "-Portal" for X-DineX-Portal ...) or, failing that, its pre-rename X-Tellex name. */
internal fun ApplicationRequest.dxHeader(suffix: String = ""): String? = header("X-DineX$suffix") ?: header("X-Tellex$suffix")

/** A cookie under its DineX name or the name it had before the rename. */
internal fun ApplicationRequest.cookieOr(name: String, legacy: String): String? = cookies[name] ?: cookies[legacy]
