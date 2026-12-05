package sa.patches

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.removeInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.ResourcePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.intOption
import app.morphe.patcher.patch.rawResourcePatch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.patch.booleanOption
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import gtade.patches.extractNativeLibsPatch
import gtade.patches.loadLibraryArg
import gtade.patches.refreshExtensionClasses

// Classic GTA: San Andreas 2.11 (not the Definitive Edition): its own engine in libGame.so, which exports ~22,000 C++
// symbols. The mods find the game's code by those names and by instruction patterns, never by address.
val GTASA_CLASSIC = Compatibility(
    name = "GTA: SA (classic)",
    packageName = "com.rockstargames.gtasa",
    apkFileType = ApkFileType.APK,
    appIconColor = 0x1B1B1B,
    targets = listOf(AppTarget(version = "2.11.311")),
)

private const val GAME_NATIVE = "Lcom/rockstargames/oswrapper/GameNative;"
private const val START_MODLOADER = "Lgtade/boot/Boot;->startModloader()V"

// Boot copies assets/gtade/files/ to Android/data/com.rockstargames.gtasa/files/, where the mod loader reads its mods.
private const val MODS = "assets/gtade/files/modloader"
private const val PERF_OVERLAY = "$MODS/PerfOverlay"

// gtade.boot.Boot.SET_BY_PATCH: on lines with it, a re-patch writes the patch's value over the user's.
private const val SET_BY_PATCH = "; set by the patch"

/** Bytes of a file bundled in this patches file under src/main/resources/sa/ (native/sa/build.sh). */
private fun bundled(name: String): ByteArray =
    object {}.javaClass.getResourceAsStream("/sa/$name")?.use { it.readBytes() }
        ?: throw PatchException("$name is missing from the patches file")

private fun isStartModloader(ins: BuilderInstruction): Boolean {
    val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference ?: return false
    return ins.opcode == Opcode.INVOKE_STATIC && "${ref.definingClass}->${ref.name}()V" == START_MODLOADER
}

private val modloaderLibrariesPatch = rawResourcePatch {
    execute {
        // Re-patching an installed patched game: drop the previous selection's files (see the DE amlLibraryPatch).
        delete("assets/gtade/")
        for (lib in String(bundled("modloader/libs.list"), Charsets.UTF_8).lines().filter { it.isNotBlank() })
            get("lib/arm64-v8a/$lib", false).writeBytes(bundled("modloader/$lib"))
    }
}

@Suppress("unused")
val modloaderPatch = bytecodePatch(
    name = "Add mod loader",
    description = "Adds Mod Loader, a port of the PC modloader by thelink2012 (github.com/RAZORRZR0/modloader-android). " +
        "Put mods in folders under Android/data/com.rockstargames.gtasa/files/modloader/: data files, models and " +
        "textures (.dff, .txd, .col, .ifp, replacing the IMG archives' entries), text (.fxt, .gxt), main.scm and " +
        "plugins (.so) load from there without touching the game's files. Its page in the game's Options turns mods " +
        "on and off and sets their priority.",
    default = true,
) {
    compatibleWith(GTASA_CLASSIC)
    dependsOn(modloaderLibrariesPatch, extractNativeLibsPatch)
    extendWith("extensions/extension.mpe")

    execute {
        refreshExtensionClasses()
        val clinit = mutableClassDefBy(GAME_NATIVE).methods.first { it.name == "<clinit>" }
        val insns = clinit.instructions
        // An APK patched before (this call) or by modloader-android's tools/patch_apk.sh (loadLibrary("modloader")).
        for (i in insns.indices.reversed()) {
            if (isStartModloader(insns[i]) || loadLibraryArg(insns, i) == "modloader") clinit.removeInstruction(i)
        }
        val game = insns.indices.filter { loadLibraryArg(insns, it) == "Game" }
        if (game.size != 1) throw PatchException("expected one loadLibrary(\"Game\") in GameNative.<clinit>, found ${game.size}")
        // Right after the game's library: the mods are synced, then the loader hooks the game before it starts.
        clinit.addInstruction(game[0] + 1, "invoke-static {}, $START_MODLOADER")
    }
}

/** Sets [key] in PerfOverlay.ini to [value], marked so a later re-patch sets it again. */
private fun ResourcePatchContext.setPerfOverlay(vararg values: Pair<String, Any>) {
    val file = get("$PERF_OVERLAY/PerfOverlay.ini", false)
    var ini = file.readText()
    for ((key, value) in values) {
        val line = Regex("(?m)^$key *=.*$")
        if (!line.containsMatchIn(ini)) throw PatchException("PerfOverlay.ini has no $key")
        ini = ini.replace(line, "$key = $value $SET_BY_PATCH")
    }
    file.writeText(ini)
}

/**
 * PerfOverlay (sa211/git/PerfOverlay-Android) carries the engine fixes, the overlay and the benchmark; it is
 * installed when any patch below is selected, with everything off, and each patch turns its own part on.
 */
private val perfOverlayPatch = rawResourcePatch {
    dependsOn(modloaderLibrariesPatch)  // after its delete("assets/gtade/")
    execute {
        get("$PERF_OVERLAY/libPerfOverlay.so", false).apply { parentFile.mkdirs() }.writeBytes(bundled("libPerfOverlay.so"))
        get("$PERF_OVERLAY/PerfOverlay.ini", false).writeBytes(bundled("PerfOverlay.ini"))
        setPerfOverlay(
            "ShowOverlay" to 0, "FastRenderQueue" to 0, "FrameLimiter" to -1, "PerformanceHint" to 0, "Benchmark" to 0,
        )
    }
}

@Suppress("unused")
val fastRenderQueuePatch = rawResourcePatch(
    name = "Speed up rendering",
    description = "Fixes the engine's biggest bottleneck. The game thread hands its drawing to a render thread " +
        "through a command queue, but the render thread held the queue's lock while running every command, so the two " +
        "threads took turns instead of working at the same time and woke each other with a system call per command. " +
        "With the fix the render thread draws without the lock. On a Poco F6 with heavy mods, in the 2-minute " +
        "benchmark flight: 41.7 to 59 FPS on average, 1% lows 19.6 to 31-35 FPS, and frames over 50 ms 62 to 2-7. " +
        "Installs PerfOverlay in the mod loader's folder; " +
        "FastRenderQueue = 0 in its PerfOverlay.ini turns the fix off.",
    default = true,
) {
    compatibleWith(GTASA_CLASSIC)
    dependsOn(modloaderPatch, perfOverlayPatch)
    execute { setPerfOverlay("FastRenderQueue" to 1) }
}

@Suppress("unused")
val frameRatePatch = rawResourcePatch(
    name = "Unlock 60 FPS",
    description = "Keeps the game's frame limiter off, so it runs at up to 60 FPS. The game turns the limiter on by " +
        "itself, for good, once it averages under 50 FPS for three minutes, which locks heavily modded games at 30 FPS.",
    default = true,
) {
    compatibleWith(GTASA_CLASSIC)
    dependsOn(modloaderPatch, perfOverlayPatch)
    val limit by intOption(
        key = "frameLimiter",
        default = 0,
        values = mapOf("Off: up to 60 FPS" to 0, "On: 30 FPS, cooler and longer battery" to 1, "The game decides" to -1),
        title = "Frame limiter",
        description = "Off runs at up to 60 FPS. On keeps 30 FPS. The game decides is the unpatched behaviour.",
    )
    execute { setPerfOverlay("FrameLimiter" to (limit ?: 0)) }
}

@Suppress("unused")
val performanceHintPatch = rawResourcePatch(
    name = "Raise CPU clocks for late frames",
    description = "Puts the game thread and the render thread in an Android performance hint session (Android 13 and " +
        "later) with the target frame time, so the system raises the CPU clocks when frames run late. The two threads " +
        "take turns, so neither looks busy on its own and the governor otherwise keeps the clocks low.",
    default = true,
) {
    compatibleWith(GTASA_CLASSIC)
    dependsOn(modloaderPatch, perfOverlayPatch)
    val target by intOption(
        key = "targetFps",
        default = 60,
        values = mapOf("60 FPS" to 60, "45 FPS" to 45, "30 FPS" to 30),
        title = "Target frame rate",
        description = "The frame time the system is asked to keep. The overlay also colours its numbers against it.",
    )
    execute { setPerfOverlay("PerformanceHint" to 1, "TargetFps" to (target ?: 60)) }
}

@Suppress("unused")
val overlayPatch = rawResourcePatch(
    name = "Show performance overlay",
    description = "Shows an RTSS-style overlay over the game: FPS, frame time, 1% and 0.1% lows, a frame time graph, " +
        "CPU load (whole game and main thread), CPU cluster clocks, RAM, battery charge, power draw and temperature, " +
        "and the phone's thermal state. Its look and every line can be changed in Android/data/" +
        "com.rockstargames.gtasa/files/modloader/PerfOverlay/PerfOverlay.ini.",
    default = false,
) {
    compatibleWith(GTASA_CLASSIC)
    dependsOn(modloaderPatch, perfOverlayPatch)
    val position by intOption(
        key = "position",
        default = 0,
        values = mapOf("Top left, next to the radar" to 0, "Top right" to 1, "Bottom left" to 2, "Bottom right" to 3),
        title = "Position",
        description = "The corner of the screen the overlay sits in.",
    )
    val scale by stringOption(
        key = "scale",
        default = "1.0",
        values = mapOf("Small" to "0.75", "Normal" to "1.0", "Large" to "1.5"),
        title = "Text size",
        description = "Size of the overlay's text.",
    )
    val graph by booleanOption(
        key = "graph",
        default = true,
        title = "Frame time graph",
        description = "A bar per frame, so stutters show as spikes.",
    )
    val system by booleanOption(
        key = "system",
        default = true,
        title = "CPU, RAM, battery and temperature",
        description = "The lines under the frame rate. Off leaves only FPS, frame time and lows.",
    )
    execute {
        val sys = if (system != false) 1 else 0
        setPerfOverlay(
            "ShowOverlay" to 1, "Position" to (position ?: 0), "OffsetX" to (if ((position ?: 0) == 0) 0.16 else 0.01),
            "Scale" to (scale ?: "1.0"), "ShowGraph" to (if (graph != false) 1 else 0),
            "ShowCpu" to sys, "ShowCpuFreq" to sys, "ShowGpu" to sys, "ShowTemps" to sys, "ShowRam" to sys, "ShowBattery" to sys,
        )
    }
}

@Suppress("unused")
val benchmarkPatch = rawResourcePatch(
    name = "Add benchmark mode",
    description = "Runs a repeatable stutter test at every start: shortly after the game shows, the player flies in a " +
        "straight line from Grove Street to San Fierro (5 km), 0.6 m above the ground or the roofs below and through " +
        "walls, while traffic and pedestrians spawn around them as when driving. The overlay shows the progress, then " +
        "the average FPS, 1% low, frames over 50 ms and the worst frame; each result is also added to " +
        "files/modloader/PerfOverlay/Benchmark.txt. Start it on foot. Patch again without it to stop it.",
    default = false,
) {
    compatibleWith(GTASA_CLASSIC)
    dependsOn(modloaderPatch, perfOverlayPatch)
    val speed by intOption(
        key = "speed",
        default = 40,
        values = mapOf("Driving: 40 m/s, 144 km/h" to 40, "Fast: 80 m/s" to 80, "Walking pace: 10 m/s" to 10),
        title = "Speed",
        description = "Faster asks more of the streaming; traffic and pedestrians keep up at driving speed.",
    )
    val delay by intOption(
        key = "delay",
        default = 15,
        title = "Start delay",
        description = "Seconds after the game shows before the flight starts, so the save can finish loading.",
        validator = { v: Int? -> v != null && v in 1..600 },
    )
    execute { setPerfOverlay("Benchmark" to 1, "BenchmarkSpeed" to (speed ?: 40), "BenchmarkDelay" to (delay ?: 15)) }
}
