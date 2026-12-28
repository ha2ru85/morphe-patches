/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3580
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.continuewatching

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterImmediately
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

/**
 * Runs on playback progress, for a video the server sent the prompt with. The last instruction
 * branches on the time since the last user interaction compared with the server provided limit.
 * Above the limit the app shows the prompt, then pauses. This is the only place it starts from.
 */
internal object InactivityLimitFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "V",
    parameters = listOf("Ljava/lang/Object;"),
    filters = listOf(
        literal(126827209L),
        fieldAccess(
            opcode = Opcode.SGET_OBJECT,
            definingClass = "Ljava/util/concurrent/TimeUnit;",
            name = "SECONDS"
        ),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            definingClass = "Ljava/util/concurrent/TimeUnit;",
            name = "toMillis",
            location = MatchAfterWithin(5)
        ),
        opcode(Opcode.CMP_LONG, location = MatchAfterWithin(2)),
        opcode(Opcode.IF_LEZ, location = MatchAfterImmediately()),
        fieldAccess(
            opcode = Opcode.SGET_OBJECT,
            definingClass = "Ljava/util/concurrent/TimeUnit;",
            name = "MILLISECONDS",
            location = MatchAfterImmediately()
        ),
        opcode(Opcode.IF_GTZ, location = MatchAfterWithin(20))
    )
)
