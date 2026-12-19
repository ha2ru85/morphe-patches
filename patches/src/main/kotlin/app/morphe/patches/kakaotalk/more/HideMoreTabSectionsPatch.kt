/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.more

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patches.kakaotalk.shared.Constants.COMPATIBILITY_KAKAOTALK
import app.morphe.patches.kakaotalk.shared.addListFilterMethod

/** Sections of the More tab home that are hidden. The app shows the names the server sends. */
private val HIDDEN_SECTION_NAMES = listOf("라이프", "쇼핑", "지갑")

/** A string literal for smali, with every character that is not plain ASCII as a \u escape. */
private fun smaliString(text: String) = text.map { char ->
    if (char.code in 0x20..0x7e && char != '"' && char != '\\') char.toString()
    else "\\u%04x".format(char.code)
}.joinToString("", "\"", "\"")

@Suppress("unused")
val hideMoreTabSectionsPatch = patch(
    name = "Hide More tab sections",
    description = "Hides the Life, Shopping and Wallet sections of the More tab home. " +
            "The services in them still open from the icons at the top, the Wallet chip and elsewhere.",
) {
    compatibleWith(COMPATIBILITY_KAKAOTALK)

    execute {
        val nameField = ServiceCategoryToStringFingerprint.instructionMatches[1].fieldReference.let {
            "${it.definingClass}->${it.name}:${it.type}"
        }

        MoreTabServiceSectionsFingerprint.method.apply {
            val filter = addListFilterMethod(
                definingClass,
                "patch_hideServiceSections",
                buildString {
                    appendLine("instance-of v3, v2, $SERVICE_CATEGORY_CLASS")
                    appendLine("if-eqz v3, :keep")
                    appendLine("move-object v3, v2")
                    appendLine("check-cast v3, $SERVICE_CATEGORY_CLASS")
                    appendLine("iget-object v3, v3, $nameField")
                    appendLine("if-eqz v3, :keep")
                    appendLine("invoke-virtual { v3 }, Ljava/lang/String;->trim()Ljava/lang/String;")
                    appendLine("move-result-object v3")
                    HIDDEN_SECTION_NAMES.forEach { name ->
                        appendLine("const-string v4, ${smaliString(name)}")
                        appendLine("invoke-virtual { v4, v3 }, Ljava/lang/String;->equals(Ljava/lang/Object;)Z")
                        appendLine("move-result v4")
                        appendLine("if-nez v4, :loop")
                    }
                    appendLine("goto :keep")
                }
            )

            // p0 is the list of sections.
            addInstructions(
                0,
                """
                    invoke-static { p0 }, $filter
                    move-result-object p0
                """
            )
        }
    }
}
