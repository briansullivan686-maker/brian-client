package com.brian.pathwalker.api.messaging

import com.brian.pathwalker.PathWalker
import com.brian.pathwalker.config.theme.Theme
import foo.starred.kontext.abstraction.chat.message.MinecraftMessages
import foo.starred.kontext.api.text.parser.impl.parse

/** Client-side chat output. Supports the same `<color>` tags as the GUI text. */
object Chat {
    /** In the theme's accent, as the menu's name is. */
    private val PREFIX: String get() = "${Theme.Lavender.tag}[Void]<r> "

    fun info(message: String) {
        PathWalker.LOGGER.info(message)
        runCatching { MinecraftMessages.display("$PREFIX$message".parse()) }
    }
}
