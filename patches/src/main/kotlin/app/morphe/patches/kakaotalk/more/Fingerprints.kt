/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.kakaotalk.more

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

internal const val SERVICE_CATEGORY_CLASS = "Lcom/kakao/talk/moretab/data/model/ServiceCategoryDto;"

/**
 * ServiceCategoryDto.toString(). The first String field it reads is the name of the section,
 * such as 라이프, 쇼핑 or 지갑.
 */
internal object ServiceCategoryToStringFingerprint : Fingerprint(
    definingClass = SERVICE_CATEGORY_CLASS,
    name = "toString",
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
    filters = listOf(
        string("ServiceCategoryDto(name="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = "Ljava/lang/String;",
        )
    )
)

/**
 * The function of MoreTabDomainMapper that makes the service sections of the More tab home
 * from `(List<ServiceCategoryDto>, badges, clicked badges)`.
 */
internal object MoreTabServiceSectionsFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "Ljava/util/ArrayList;",
    parameters = listOf("Ljava/util/List;", "Ljava/util/Map;", "Ljava/util/Map;"),
    custom = { _, classDef ->
        classDef.sourceFile == "MoreTabDomainMapper.kt"
    }
)
