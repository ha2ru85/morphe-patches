/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.chat

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.patch
import app.morphe.patches.kakaotalk.shared.Constants.COMPATIBILITY_KAKAOTALK
import app.morphe.patches.kakaotalk.shared.addListFilterMethod
import app.morphe.patches.kakaotalk.shared.enumNameIsOneOfSmali
import com.android.tools.smali.dexlib2.AccessFlags

/** Folder types (FolderType enum) whose chips stay: All, Unread and the folder settings (+) chip. */
private val KEPT_FOLDER_TYPES = listOf("ALL", "UNREAD", "SETTING")

/** View type of the folder settings (+) chip. */
private val KEPT_CHIP_VIEW_TYPES = listOf("SETTING")

@Suppress("unused")
val simplifyChatFoldersPatch = patch(
    name = "Simplify chat folder chips",
    description = "Shows only the All, Unread and + chips above the chat list. " +
            "Chips such as ChatGPT, Calls, Open chat and your own folders are hidden. The folders still exist.",
) {
    compatibleWith(COMPATIBILITY_KAKAOTALK)

    execute {
        val itemType = FolderChatTabItemToStringFingerprint.method.definingClass
        val itemFields = classDefBy(itemType).fields.filter { field ->
            !AccessFlags.STATIC.isSet(field.accessFlags)
        }

        fun isEnum(type: String, sourceFile: String) = classDefByOrNull(type)?.let { classDef ->
            AccessFlags.ENUM.isSet(classDef.accessFlags) && classDef.sourceFile == sourceFile
        } == true

        // FolderChatTabItem.type: FolderType (ALL, UNREAD, CHAT_GPT, CECALL, ...).
        val folderTypeField = itemFields.single { isEnum(it.type, "FolderType.kt") }
        // FolderChatTabItem.viewType: FOLDER, SETTING or BOOSTING_FOLDER.
        val viewTypeField = itemFields.single { isEnum(it.type, "FolderChatTabItem.kt") }

        FolderChatSubmitChipsFingerprint.method.apply {
            val filter = addListFilterMethod(
                definingClass,
                "patch_filterFolderChips",
                """
                    instance-of v3, v2, $itemType
                    if-eqz v3, :keep
                    move-object v3, v2
                    check-cast v3, $itemType
                    iget-object v3, v3, $itemType->${folderTypeField.name}:${folderTypeField.type}
                    ${enumNameIsOneOfSmali("v3", KEPT_FOLDER_TYPES, "folder_type")}
                    move-object v3, v2
                    check-cast v3, $itemType
                    iget-object v3, v3, $itemType->${viewTypeField.name}:${viewTypeField.type}
                    ${enumNameIsOneOfSmali("v3", KEPT_CHIP_VIEW_TYPES, "view_type")}
                """
            )

            addInstructions(
                0,
                """
                    invoke-static { p1 }, $filter
                    move-result-object p1
                """
            )
        }
    }
}
