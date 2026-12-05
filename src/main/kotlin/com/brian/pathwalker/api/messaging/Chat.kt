package com.brian.pathwalker.api.messaging

import com.brian.pathwalker.PathWalker
import foo.starred.kontext.abstraction.chat.message.MinecraftMessages
import foo.starred.kontext.api.text.parser.impl.parse

/** Client-side chat output. Supports the same `<color>` tags as the GUI text. */
object Chat {
    private const val PREFIX = "<#B4BEFE>[Brian Client]<reset> "

    fun info(message: String) {
        PathWalker.LOGGER.info(message)
        runCatching { MinecraftMessages.display("$PREFIX$message".parse()) }
    }
}
