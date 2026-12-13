package com.brian.pathwalker.module.impl

import com.brian.pathwalker.config.dsl.impl.category.ConfigCategory
import com.brian.pathwalker.module.base.Module
import com.pathwalker.mining.TreeView

/**
 * Tree Overlay and your tree list (com.pathwalker.mining.TreeView): shift + right-click a log to add its tree to the
 * list or take it off. Listed trees glow, seen through blocks, numbered; other standing trees are shaded faintly. The
 * list is kept per server and stays when the game is closed.
 */
object TreeOverlayModule : Module(
    "Tree Overlay",
    "Shift + right-click a tree to add it to your list or take it off. Listed trees glow through blocks, numbered.",
    ConfigCategory.FORAGING
) {
    private val numbers by config.switch("Numbers", true)
        .description("The list number over each listed tree (#3), and \"#3 growing\" while a listed tree is chopped down.")
    private val others by config.switch("Other trees", true)
        .description("Faintly shades the standing trees not on your list, so you can see what there is to add.")
    private val through by config.switch("Through blocks", true)
        .description("Seen through leaves and walls too.")
    private val range by config.slider("Range", 32, 8, 64, " blocks")
        .description("How far round you trees are shown.")
    private val color by config.colorPicker("Colour", 0xFF7CF29A.toInt())
        .description("The colour listed trees glow in.")
    private val _clear by config.button("Clear list here") { TreeView.clearHere() }
        .description("Empties the tree list for the server and dimension you are in.")

    /** Called every tick (PathWalkerClient). */
    @JvmStatic
    fun push() = TreeView.settings(enabled, numbers, others, through, range, color)
}
