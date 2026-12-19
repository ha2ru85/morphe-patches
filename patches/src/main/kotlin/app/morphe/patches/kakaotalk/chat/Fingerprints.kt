/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.chat

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.string

/**
 * FolderChatTabItem.toString(). Its class is the item of the folder chip row of the chat tab.
 */
internal object FolderChatTabItemToStringFingerprint : Fingerprint(
    name = "toString",
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
    filters = listOf(
        string("FolderChatTabItem(folderId=")
    )
)

/**
 * The method of FolderChatFragment that gives the folder chips to the adapter of the chip row:
 * `(List<FolderChatTabItem>, boolean)`. It calls ListAdapter.submitList.
 */
internal object FolderChatSubmitChipsFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("Ljava/util/List;", "Z"),
    filters = listOf(
        methodCall(name = "submitList")
    ),
    custom = { _, classDef ->
        classDef.sourceFile == "FolderChatFragment.kt"
    }
)
