package com.alayshoo.nuo.server

/**
 * Messages that waited and went together are one message to Nuo, and one box
 * each in the chat. What parts them is a line between them holding only two
 * characters that show nothing: how the one before and the one after were
 * said. Being in the text, it is kept with it by any server, and Nuo reads a
 * blank line.
 */
object Bubbles {
    data class Bubble(val text: String, val dictated: Boolean)

    private const val Typed = '\u2063'
    private const val Spoken = '\u2064'
    private val Between = Regex("\n([$Typed$Spoken])([$Typed$Spoken])\n")

    /** Characters a join adds. */
    const val Extra = 4

    private fun mark(b: Bubble) = if (b.dictated) Spoken else Typed

    fun join(all: List<Bubble>): String = buildString {
        all.forEachIndexed { i, b ->
            if (i > 0) append('\n').append(mark(all[i - 1])).append(mark(b)).append('\n')
            append(b.text)
        }
    }

    /** [message], box by box; [dictated] is how one that went alone was said. */
    fun split(message: String, dictated: Boolean): List<Bubble> {
        val joins = Between.findAll(message).toList()
        if (joins.isEmpty()) return listOf(Bubble(message, dictated))
        val texts = message.split(Between)
        return texts.mapIndexed { i, t ->
            val mark = if (i == 0) joins[0].groupValues[1] else joins[i - 1].groupValues[2]
            Bubble(t, mark.single() == Spoken)
        }
    }

    /** [message] as it is to be edited: only blank lines between. */
    fun plain(message: String): String = message.replace(Between, "\n\n")
}
