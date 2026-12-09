package com.tellex.pos.core

/** Shared by the Android app and the cloud: reading the simple CSV files restaurants import (menu, customers). */
object Csv {
    /** Non-blank lines of [text], without a byte-order mark or Windows line ends. */
    fun lines(text: String): List<String> =
        text.replace("﻿", "").lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }

    /** One line into trimmed cells; quotes may wrap a cell with commas, and "" inside quotes is one quote. */
    fun split(line: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false; var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' && q && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                ch == '"' -> q = !q
                ch == ',' && !q -> { out += sb.toString().trim(); sb.clear() }
                else -> sb.append(ch)
            }
            i++
        }
        out += sb.toString().trim()
        return out
    }
}
