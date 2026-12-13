/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.config.ui.pages.module.elements.group

import com.mojang.blaze3d.platform.InputConstants
import foo.starred.cascade.animation.extension.impl.animate
import foo.starred.cascade.animation.interpolator.easing.impl.EaseOutEasingInterpolator
import foo.starred.cascade.constraints.impl.data.PositionAlignment
import foo.starred.cascade.constraints.impl.position.AlignPositionConstraint
import foo.starred.cascade.constraints.impl.position.FixedPositionConstraint
import foo.starred.cascade.constraints.impl.size.FixedSizeConstraint
import foo.starred.cascade.events.impl.MouseEvent
import foo.starred.cascade.graphics.geometry.CascadeGeometricColor
import foo.starred.cascade.graphics.geometry.CascadeGeometricOffset
import foo.starred.cascade.primitives.base.impl.IPrimitiveElement
import foo.starred.cascade.primitives.impl.ImagePrimitive.Companion.image
import foo.starred.cascade.primitives.impl.RectanglePrimitive.Companion.rectangle
import com.brian.pathwalker.api.storage.ResourceAPI
import com.brian.pathwalker.config.ConfigManager
import com.brian.pathwalker.config.data.impl.ConfigGroupElementData
import com.brian.pathwalker.config.theme.Theme
import kotlin.time.Duration.Companion.milliseconds

object ConfigGroupElement {
    fun of(parent: IPrimitiveElement<*>, config: ConfigGroupElementData, function: (Boolean) -> Unit) {
        var expanded = ConfigManager.get(config.key) as? Boolean ?: !config.collapsed

        val image = image {
            location = ResourceAPI.identify("textures/gui/config/chevron.png")
            color = CascadeGeometricColor(Theme.Subtext0.argb)
            position = AlignPositionConstraint(PositionAlignment.END, PositionAlignment.CENTER)
            offset = CascadeGeometricOffset(-12f, 0f)
            size = FixedSizeConstraint(8f, 8f)
            rotation = if (expanded) -180f else -90f

            attach(parent)
        }

        rectangle {
            position = FixedPositionConstraint(0f, 0f)
            size = FixedSizeConstraint(parent.width.takeIf { it > 0f } ?: 280f, parent.height.takeIf { it > 0f } ?: 26f)
            color = CascadeGeometricColor.TRANSPARENT

            on<MouseEvent.Press> {
                cancel()
                if (button != InputConstants.MOUSE_BUTTON_LEFT) return@on

                expanded = !expanded
                ConfigManager.update(config.key, expanded)

                animate(250.milliseconds, EaseOutEasingInterpolator) {
                    image::rotation to (if (expanded) -180f else -90f)
                }

                function(expanded)
            }

            attach(parent)
        }
    }
}
