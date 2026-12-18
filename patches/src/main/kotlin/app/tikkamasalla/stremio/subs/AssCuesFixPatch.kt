package app.tikkamasalla.stremio.subs

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.tikkamasalla.stremio.introskip.Constants
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val ASS_CUES_FIX = "Lapp/tikkamasalla/stremio/subs/AssCuesFix;"
private const val ASS_TRACK = "Lio/github/peerless2012/ass/AssTrack;"
private const val ASS_RENDER = "Lio/github/peerless2012/ass/AssRender;"

/**
 * ExoPlayer's libass CUES-mode parser renders every ASS event with AssRender's current track, not the
 * parser's own track. A sideloaded .ass is parsed in one shot at load, before the render track has
 * switched to it, so all cues come out empty. Bracket every parse with AssCuesFix.enter/exit: the
 * extension swaps the render to the parser's own AssTrack under a global lock and restores it on exit.
 */
@Suppress("unused")
val assCuesFixPatch = bytecodePatch(
    name = "Fix local ASS subtitles in ExoPlayer",
    description = "Makes ExoPlayer's libass render each ASS subtitle track with its own track, so an .ass " +
        "file loaded from device (with \"SSA / ASS Subtitles\" on) is no longer parsed before its track " +
        "is selected and shows its cues reliably.",
    default = true,
) {
    compatibleWith(Constants.STREMIO_COMPATIBILITY)
    extendWith("extensions/extension.mpe")

    execute {
        // Parser method: the one implementation that invokes both AssTrack.getEvents() and
        // AssRender.renderFrame(...). Must be unique.
        var matchClass: ClassDef? = null
        var matchMethod: Method? = null
        var matches = 0
        classDefForEach { cd ->
            for (m in cd.methods) {
                val insns = m.implementation?.instructions ?: continue
                var getEvents = false
                var renderFrame = false
                for (ins in insns) {
                    val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference ?: continue
                    if (ref.definingClass == ASS_TRACK && ref.name == "getEvents" && ref.parameterTypes.isEmpty()) {
                        getEvents = true
                    } else if (ref.definingClass == ASS_RENDER && ref.name == "renderFrame") {
                        renderFrame = true
                    }
                }
                if (getEvents && renderFrame) {
                    matches++
                    matchClass = cd
                    matchMethod = m
                }
            }
        }
        val foundClass = matchClass
        val found = matchMethod
        if (matches != 1 || foundClass == null || found == null) {
            throw PatchException("ASS cues parser method: $matches candidates (expected 1)")
        }
        val method = mutableClassDefBy(foundClass).methods.single {
            it.name == found.name &&
                it.parameterTypes.map { p -> p.toString() } == found.parameterTypes.map { p -> p.toString() } &&
                it.returnType == found.returnType
        }
        if (AccessFlags.STATIC.isSet(method.accessFlags)) {
            throw PatchException("ASS cues parser method is static")
        }
        val impl = method.implementation ?: throw PatchException("ASS cues parser method has no code")

        // First parameter (this) register used for the hook invoke.
        val insCount = 1 + method.parameterTypes.sumOf { t ->
            val s = t.toString()
            if (s == "J" || s == "D") 2 else 1
        }
        val p0 = impl.registerCount - insCount
        if (p0 < 0 || p0 >= impl.registerCount) throw PatchException("ASS cues parser: bad this register $p0")
        val enterInsn = if (p0 <= 15) {
            "invoke-static {v$p0}, $ASS_CUES_FIX->enter(Ljava/lang/Object;)V"
        } else {
            "invoke-static/range {v$p0 .. v$p0}, $ASS_CUES_FIX->enter(Ljava/lang/Object;)V"
        }
        val exitInsn = if (p0 <= 15) {
            "invoke-static {v$p0}, $ASS_CUES_FIX->exit(Ljava/lang/Object;)V"
        } else {
            "invoke-static/range {v$p0 .. v$p0}, $ASS_CUES_FIX->exit(Ljava/lang/Object;)V"
        }

        val insns = impl.instructions.toList()
        val returns = insns.indices.filter { insns[it].opcode == Opcode.RETURN_VOID }
        if (returns.isEmpty()) throw PatchException("ASS cues parser method has no return-void")
        // Replace each return-void instead of inserting before it: branches that jump straight to the
        // return still land on the exit call (same instruction index), then fall through to a fresh return.
        for (idx in returns.asReversed()) {
            method.replaceInstruction(idx, exitInsn)
            method.addInstructions(idx + 1, "return-void")
        }
        method.addInstructions(0, enterInsn)

        java.util.logging.Logger.getLogger("AssCuesFixPatch").info(
            "ASS cues parser: ${foundClass.type}.${found.name} (${returns.size} return-void, this v$p0)",
        )
    }
}
