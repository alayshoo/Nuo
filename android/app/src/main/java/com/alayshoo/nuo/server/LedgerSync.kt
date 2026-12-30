package com.alayshoo.nuo.server

/** How what is on screen, the ledger, the calendar or a chat, stands against the server's. */
enum class LedgerSync {
    /** A fresh one is on its way; what is on screen may be the one kept on the phone. */
    Syncing,
    /** What is on screen is what the server sent last. */
    Synced,
    /** The server couldn't be reached: what is on screen is the one kept on the phone. */
    Failed,
}
