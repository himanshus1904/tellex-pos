package com.tellex.pos.core

enum class Lang { EN, HI }

/** A bilingual string. Defining both at once guarantees nothing ships untranslated. */
data class L(val en: String, val hi: String) {
    fun get(lang: Lang): String = if (lang == Lang.HI) hi else en
    fun fmt(lang: Lang, vararg args: Any?): String = get(lang).format(*args)
}

/** A user-facing failure. Use cases throw this; UI shows [msg] in the current language. */
open class PosError(val msg: L) : Exception(msg.en)
