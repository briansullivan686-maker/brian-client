package com.brian.pathwalker.config.ui

import com.brian.pathwalker.config.theme.Theme
import foo.starred.cascade.constraints.impl.position.FixedPositionConstraint
import foo.starred.cascade.constraints.impl.size.FixedSizeConstraint
import foo.starred.cascade.effects.impl.OuterGlowEffect
import foo.starred.cascade.graphics.geometry.CascadeGeometricColor
import foo.starred.cascade.graphics.geometry.CascadeGeometricRadius
import foo.starred.cascade.primitives.base.impl.IPrimitiveElement
import foo.starred.cascade.primitives.impl.RoundedRectanglePrimitive.Companion.roundedRectangle

/**
 * Void's mark: an eclipse. A disc of the theme's accent with its light round it, the void set over it a little off
 * centre so the rim is a hair on one side and a crescent on the other, and one star by the thin side. Drawn from the
 * GUI's own shapes, so it is sharp at any size and takes the colours of whichever theme is set (the mod's icon,
 * assets/pathwalker/icon.png, is the same mark in the Void theme's colours: tools/void-icon.js).
 */
object VoidLogo {
    /** Draws the mark in [parent], its box [d] across with its top left corner at ([x], [y]). */
    fun attach(parent: IPrimitiveElement<*>, x: Float, y: Float, d: Float) {
        disc(parent, x, y, d, Theme.Lavender.argb, glow = Theme.Lavender.alpha(0.60f))
        // The far side of the rim takes the theme's second colour.
        disc(parent, x + d * 0.36f, y + d * 0.36f, d * 0.58f, Theme.Mauve.argb)
        val hole = d * 0.80f
        val at = (d - hole) / 2f - d * 0.065f
        disc(parent, x + at, y + at, hole, Theme.Crust.argb)
        val star = d * 0.13f
        disc(parent, x + d * 0.90f, y - d * 0.02f, star, Theme.Text.argb, glow = Theme.Text.alpha(0.45f))
    }

    private fun disc(parent: IPrimitiveElement<*>, x: Float, y: Float, d: Float, argb: Int, glow: Int? = null) {
        roundedRectangle {
            position = FixedPositionConstraint(x, y)
            size = FixedSizeConstraint(d, d)
            color = CascadeGeometricColor(argb)
            radius = CascadeGeometricRadius(d / 2f)
            interact = false
            if (glow != null) {
                effect(OuterGlowEffect {
                    blur = d * 0.45f
                    color = CascadeGeometricColor(glow)
                    radius = CascadeGeometricRadius(d / 2f)
                })
            }
            attach(parent)
        }
    }
}
