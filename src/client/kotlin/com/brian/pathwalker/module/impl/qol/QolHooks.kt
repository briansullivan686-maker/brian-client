package com.brian.pathwalker.module.impl.qol


/**
 * What the QOL modules' mixins ask, in one place the Java side can call: each answer comes from the module, which is off
 * unless switched on in the QOL tab.
 */
object QolHooks {
    /** Fullbright: how strongly to light everything (0 = not at all). */
    @JvmStatic
    fun fullbright(): Float = FullbrightModule.strength()

    /** Zoom: what to divide the field of view by (1 = not zoomed). */
    @JvmStatic
    fun zoom(): Float = ZoomModule.factor().toFloat()

    /** Zoom: the scroll wheel turned; true when the zoom took it (so the hotbar doesn't move). */
    @JvmStatic
    fun scrolled(amount: Double): Boolean = ZoomModule.scrolled(amount)

    /** Zoom: how much to slow the mouse down by (1 = not at all). */
    @JvmStatic
    fun mouseScale(): Double = ZoomModule.mouseScale()

    /** Hide hurt shake. */
    @JvmStatic
    fun hideHurtShake(): Boolean = HurtShakeModule.enabled

    /** No fire overlay: whether to leave the fire out altogether. */
    @JvmStatic
    fun hideFire(): Boolean = FireOverlayModule.hidden()

    /** No fire overlay: how far down to draw it (vanilla -0.3). */
    @JvmStatic
    fun fireHeight(vanilla: Float): Float = FireOverlayModule.height(vanilla)

    /** No fire overlay: its colour, with the alpha changed (vanilla 0xE5FFFFFF). */
    @JvmStatic
    fun fireColor(vanilla: Int): Int = FireOverlayModule.color(vanilla)

}
