package com.tellex.pos.cloudproto

import kotlinx.serialization.Serializable

/*
 * The restaurant's colour. The server derives every shade from the one colour its owner picked (cloud Theme.kt) and
 * hands out this finished set, so the website, the counter app and the public bill page can never disagree.
 * Field names are the shared vocabulary: on the website each one is a CSS variable (primary -> --brand, onPrimary ->
 * --on-brand, primaryText -> --brand-text, primaryDark -> --brand-dark, onPrimaryDark -> --on-brand-dark,
 * primarySoft -> --brand-soft, primaryMid -> --brand-mid, primaryBright -> --brand-bright). A test keeps the lists equal.
 * All values are "#RRGGBB" in capitals.
 */
@Serializable class ThemeTokens(
    /** Fills: buttons, top bars. */
    val primary: String,
    /** Text and icons on [primary]; white whenever that is readable, otherwise near-black. */
    val onPrimary: String,
    /** The colour used as text, an icon or a border on white and paper (links, active menu item, chips). */
    val primaryText: String,
    /** The dark shade: side bars, the kitchen screen's bars. Always readable with white. */
    val primaryDark: String,
    val onPrimaryDark: String,
    /** The soft tint: chips, selected rows, highlights. */
    val primarySoft: String,
    /** Hover and pressed. */
    val primaryMid: String,
    /** Bright accent: focus ring, charts' emphasis. */
    val primaryBright: String,
)

/**
 * What the Colours screen shows. [pick] is the colour the owner chose (null = DineX default); [tokens] is what every
 * screen will use, which can differ from the pick when it had to be adjusted so text stays readable ([adjust]).
 * [warnings] are soft: they never block saving.
 */
@Serializable class ThemeDto(
    val pick: String? = null,
    val isDefault: Boolean = true,
    val tokens: ThemeTokens,
    /** "" (used as chosen), "DARKENED" (made slightly darker so white text is readable) or "DARK_TEXT" (a light colour, so text on it is dark). */
    val adjust: String = "",
    /** "ERROR_LOOKALIKE", "VERY_LIGHT", "VERY_DARK". */
    val warnings: List<String> = emptyList(),
    val updatedAt: Long? = null,
)

@Serializable class ThemeReq(val primary: String)
