package com.tellex.pos.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.tellex.pos.core.Lang
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.store by preferencesDataStore("device_prefs")

/** Per-device (not per-restaurant) preferences. */
@Singleton
class DevicePrefs @Inject constructor(@ApplicationContext private val ctx: Context) {
    private val kLang = stringPreferencesKey("lang")

    val lang: Flow<Lang> = ctx.store.data.map { p -> runCatching { Lang.valueOf(p[kLang] ?: "EN") }.getOrDefault(Lang.EN) }
    suspend fun langNow(): Lang = lang.first()
    suspend fun setLang(l: Lang) { ctx.store.edit { it[kLang] = l.name } }
}
