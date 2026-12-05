package com.brian.pathwalker.config.theme

import com.brian.pathwalker.config.theme.base.IThemeColorScheme

/**
 * Colour roles used by the GUI. Every UI file reads colours through [Theme], so
 * swapping the active palette recolours the whole interface.
 *
 * Role names keep Catppuccin's naming (the palette Ionic's UI was designed with):
 * [lavender] is the main accent, [crust]→[surface2] go from darkest to lightest
 * background, [text]/[subtext0]/[overlay0] go from brightest to dimmest text.
 */
data class ThemePalette(
    val name: String,
    val text: Int,
    val subtext0: Int,
    val overlay0: Int,
    val surface2: Int,
    val surface1: Int,
    val surface0: Int,
    val base: Int,
    val mantle: Int,
    val crust: Int,
    val lavender: Int,
    val mauve: Int,
    val blue: Int,
    val green: Int,
    val red: Int,
    val peach: Int,
)

/** A single resolved colour. [argb] is 0xAARRGGBB, [tag] is a `<#RRGGBB>` text tag. */
class ThemeColor(override val argb: Int) : IThemeColorScheme {
    override val rgba: Int = (argb shl 8) or (argb ushr 24)
    val tag: String = "<#%06X>".format(argb and 0xFFFFFF)
}

object Theme {
    private fun rgb(hex: Int): Int = hex or (0xFF shl 24)

    val palettes: List<ThemePalette> = listOf(
        ThemePalette("Midnight",
            text = rgb(0xE6E6EB), subtext0 = rgb(0xA0A0AB), overlay0 = rgb(0x686873),
            surface2 = rgb(0x45454D), surface1 = rgb(0x323238), surface0 = rgb(0x242429),
            base = rgb(0x18181C), mantle = rgb(0x111114), crust = rgb(0x0A0A0C),
            lavender = rgb(0x8AA4F8), mauve = rgb(0xB09AF0), blue = rgb(0x7AA2F7),
            green = rgb(0x9ECE6A), red = rgb(0xF7768E), peach = rgb(0xFF9E64)),
        ThemePalette("AMOLED",
            text = rgb(0xFFFFFF), subtext0 = rgb(0xB4B4B4), overlay0 = rgb(0x737373),
            surface2 = rgb(0x3C3C3C), surface1 = rgb(0x262626), surface0 = rgb(0x171717),
            base = rgb(0x0A0A0A), mantle = rgb(0x000000), crust = rgb(0x000000),
            lavender = rgb(0xBB86FC), mauve = rgb(0xCF9FFF), blue = rgb(0x82AAFF),
            green = rgb(0x69F0AE), red = rgb(0xFF5370), peach = rgb(0xFFAB40)),
        ThemePalette("Catppuccin Mocha",
            text = rgb(0xCDD6F4), subtext0 = rgb(0xA6ADC8), overlay0 = rgb(0x6C7086),
            surface2 = rgb(0x585B70), surface1 = rgb(0x45475A), surface0 = rgb(0x313244),
            base = rgb(0x1E1E2E), mantle = rgb(0x181825), crust = rgb(0x11111B),
            lavender = rgb(0xB4BEFE), mauve = rgb(0xCBA6F7), blue = rgb(0x89B4FA),
            green = rgb(0xA6E3A1), red = rgb(0xF38BA8), peach = rgb(0xFAB387)),
        ThemePalette("Rose Pine",
            text = rgb(0xE0DEF4), subtext0 = rgb(0x908CAA), overlay0 = rgb(0x6E6A86),
            surface2 = rgb(0x56526E), surface1 = rgb(0x44415A), surface0 = rgb(0x393552),
            base = rgb(0x2A273F), mantle = rgb(0x232136), crust = rgb(0x1B1A2B),
            lavender = rgb(0xC4A7E7), mauve = rgb(0xEA9A97), blue = rgb(0x9CCFD8),
            green = rgb(0x3E8FB0), red = rgb(0xEB6F92), peach = rgb(0xF6C177)),
        ThemePalette("Tokyo Night",
            text = rgb(0xC0CAF5), subtext0 = rgb(0xA9B1D6), overlay0 = rgb(0x565F89),
            surface2 = rgb(0x414868), surface1 = rgb(0x2F3549), surface0 = rgb(0x24283B),
            base = rgb(0x1A1B26), mantle = rgb(0x16161E), crust = rgb(0x101014),
            lavender = rgb(0x7AA2F7), mauve = rgb(0xBB9AF7), blue = rgb(0x7DCFFF),
            green = rgb(0x9ECE6A), red = rgb(0xF7768E), peach = rgb(0xFF9E64)),
        ThemePalette("Dracula",
            text = rgb(0xF8F8F2), subtext0 = rgb(0xC0C2D0), overlay0 = rgb(0x6272A4),
            surface2 = rgb(0x54576E), surface1 = rgb(0x44475A), surface0 = rgb(0x383A4A),
            base = rgb(0x282A36), mantle = rgb(0x21222C), crust = rgb(0x191A21),
            lavender = rgb(0xBD93F9), mauve = rgb(0xFF79C6), blue = rgb(0x8BE9FD),
            green = rgb(0x50FA7B), red = rgb(0xFF5555), peach = rgb(0xFFB86C)),
        ThemePalette("Nord",
            text = rgb(0xECEFF4), subtext0 = rgb(0xD8DEE9), overlay0 = rgb(0x7B88A1),
            surface2 = rgb(0x4C566A), surface1 = rgb(0x434C5E), surface0 = rgb(0x3B4252),
            base = rgb(0x2E3440), mantle = rgb(0x292E39), crust = rgb(0x242933),
            lavender = rgb(0x88C0D0), mauve = rgb(0xB48EAD), blue = rgb(0x81A1C1),
            green = rgb(0xA3BE8C), red = rgb(0xBF616A), peach = rgb(0xD08770)),
        ThemePalette("Gruvbox",
            text = rgb(0xEBDBB2), subtext0 = rgb(0xBDAE93), overlay0 = rgb(0x7C6F64),
            surface2 = rgb(0x665C54), surface1 = rgb(0x504945), surface0 = rgb(0x3C3836),
            base = rgb(0x282828), mantle = rgb(0x1D2021), crust = rgb(0x151718),
            lavender = rgb(0xFABD2F), mauve = rgb(0xD3869B), blue = rgb(0x83A598),
            green = rgb(0xB8BB26), red = rgb(0xFB4934), peach = rgb(0xFE8019)),
        ThemePalette("Catppuccin Latte (light)",
            text = rgb(0x4C4F69), subtext0 = rgb(0x6C6F85), overlay0 = rgb(0x9CA0B0),
            surface2 = rgb(0xACB0BE), surface1 = rgb(0xBCC0CC), surface0 = rgb(0xCCD0DA),
            base = rgb(0xEFF1F5), mantle = rgb(0xE6E9EF), crust = rgb(0xDCE0E8),
            lavender = rgb(0x7287FD), mauve = rgb(0x8839EF), blue = rgb(0x1E66F5),
            green = rgb(0x40A02B), red = rgb(0xD20F39), peach = rgb(0xFE640B)),
    )

    /** Index into [palettes]. 0 = Midnight, the default dark theme. */
    var index: Int = 0
        private set

    /** When non-null, replaces the palette's accent ([Lavender]). */
    var accentOverride: Int? = null
        private set

    val current: ThemePalette
        get() = palettes.getOrElse(index) { palettes[0] }

    /** Sets the palette and accent. Returns true if anything changed. */
    fun set(index: Int, accent: Int?): Boolean {
        val i = index.coerceIn(0, palettes.lastIndex)
        if (i == this.index && accent == accentOverride) return false
        this.index = i
        accentOverride = accent
        return true
    }

    val Text get() = ThemeColor(current.text)
    val Subtext0 get() = ThemeColor(current.subtext0)
    val Overlay0 get() = ThemeColor(current.overlay0)
    val Surface2 get() = ThemeColor(current.surface2)
    val Surface1 get() = ThemeColor(current.surface1)
    val Surface0 get() = ThemeColor(current.surface0)
    val Base get() = ThemeColor(current.base)
    val Mantle get() = ThemeColor(current.mantle)
    val Crust get() = ThemeColor(current.crust)
    val Lavender get() = ThemeColor(accentOverride ?: current.lavender)
    val Mauve get() = ThemeColor(current.mauve)
    val Blue get() = ThemeColor(current.blue)
    val Green get() = ThemeColor(current.green)
    val Red get() = ThemeColor(current.red)
    val Peach get() = ThemeColor(current.peach)
}
