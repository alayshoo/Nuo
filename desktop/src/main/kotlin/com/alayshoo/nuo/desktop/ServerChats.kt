package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.Attachment
import com.alayshoo.nuo.server.ChatBackend
import com.alayshoo.nuo.server.DeviceApi
import com.alayshoo.nuo.server.ServerError
import com.alayshoo.nuo.server.TurnEvent

/** What runs a call against the server, once this computer is unlocked. */
fun interface ServerCall { suspend fun run(block: suspend (DeviceApi) -> Any?): Any? }

/**
 * The chats as a computer has them: a list, what was said, and the changes
 * proposed there. No main chat, memories, tasks or files, which the server
 * keeps to the phone.
 */
class ServerChats(private val server: ServerCall) : ChatBackend {
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server.run(block) as T

    override suspend fun conversations() = call { it.conversations() }
    override suspend fun conversation(id: Long) = call { it.conversation(id) }
    override suspend fun makeWay(id: Long, turn: Long) = call { it.makeWay(id, turn) }
    override suspend fun keepGoing(id: Long, turn: Long) = call { it.keepGoing(id, turn) }
    override suspend fun stop(id: Long, turn: Long) = call { it.stopTurn(id, turn) }
    override suspend fun compact(id: Long) = call { it.compact(id) }
    override suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean) =
        call { it.chat(conversationId, message, attachments, dictated) }
    override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit) =
        call { it.chatStream(conversationId, message, attachments, dictated, onEvent) }
    override suspend fun rename(id: Long, title: String) = call { it.renameConversation(id, title) }
    override suspend fun delete(id: Long) = call { it.deleteConversation(id) }
    override suspend fun file(conversationId: Long, fileId: Long): ByteArray = throw ServerError(403, "phone_only", null)
    override suspend fun proposal(id: Long) = call { it.proposal(id) }
    override suspend fun approve(id: Long) = call { it.approveProposal(id) }
    override suspend fun reject(id: Long, note: String?) = call { it.rejectProposal(id, note) }
    override suspend fun revertCalendarRecord(id: Long) = call { it.revertCalendarRecord(id) }
}
