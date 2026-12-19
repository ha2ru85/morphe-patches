/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.shared

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

internal object Constants {
    val COMPATIBILITY_KAKAOTALK = Compatibility(
        name = "KakaoTalk",
        packageName = "com.kakao.talk",
        apkFileType = ApkFileType.APKM,
        signatures = setOf(
            "2b06cc3d47782d7c497c07f17cb5f859cd6bbcb66829f3e67b96b7a44820d2ce"
        ),
        targets = listOf(
            AppTarget(
                version = "26.11.0",
                minSdk = 29
            )
        )
    )
}

/**
 * Smali that keeps the items of the list in p0 for which the code in [keepCheck] jumps to
 * `:keep`. The current item is in v2 and v3, v4 are free. Returns a new ArrayList, or the list
 * itself if nothing would be left.
 *
 * The method needs 6 registers: v0 to v4 and p0.
 */
internal fun filterListSmali(keepCheck: String) =
    """
        new-instance v0, Ljava/util/ArrayList;
        invoke-direct { v0 }, Ljava/util/ArrayList;-><init>()V
        invoke-interface { p0 }, Ljava/util/List;->iterator()Ljava/util/Iterator;
        move-result-object v1
        :loop
        invoke-interface { v1 }, Ljava/util/Iterator;->hasNext()Z
        move-result v2
        if-eqz v2, :done
        invoke-interface { v1 }, Ljava/util/Iterator;->next()Ljava/lang/Object;
        move-result-object v2
        $keepCheck
        goto :loop
        :keep
        invoke-virtual { v0, v2 }, Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z
        goto :loop
        :done
        invoke-virtual { v0 }, Ljava/util/ArrayList;->isEmpty()Z
        move-result v2
        if-eqz v2, :filtered
        return-object p0
        :filtered
        return-object v0
    """

/**
 * Smali that jumps to `:keep` if the name of the enum in [enumRegister] is one of [names].
 * Uses v4 and changes [enumRegister]. The register must hold an enum or null.
 * [id] makes the inner label unique in the method.
 */
internal fun enumNameIsOneOfSmali(enumRegister: String, names: List<String>, id: String) =
    buildString {
        appendLine("if-eqz $enumRegister, :not_$id")
        appendLine("invoke-virtual { $enumRegister }, Ljava/lang/Enum;->name()Ljava/lang/String;")
        appendLine("move-result-object $enumRegister")
        names.forEach { name ->
            appendLine("const-string v4, \"$name\"")
            appendLine("invoke-virtual { v4, $enumRegister }, Ljava/lang/String;->equals(Ljava/lang/Object;)Z")
            appendLine("move-result v4")
            appendLine("if-nez v4, :keep")
        }
        appendLine(":not_$id")
    }

/**
 * Adds `public static List <name>(List)` to [classType], which returns the items of the list that
 * [keepCheck] keeps (see [filterListSmali]).
 *
 * @return The method reference to call with invoke-static.
 */
internal fun addListFilterMethod(
    classType: String,
    name: String,
    keepCheck: String,
): String {
    val method = ImmutableMethod(
        classType,
        name,
        listOf(ImmutableMethodParameter("Ljava/util/List;", null, null)),
        "Ljava/util/List;",
        AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
        null,
        null,
        MutableMethodImplementation(6),
    ).toMutable().apply {
        addInstructions(0, filterListSmali(keepCheck))
    }

    mutableClassDefBy(classType).methods.add(method)

    return "$classType->$name(Ljava/util/List;)Ljava/util/List;"
}
