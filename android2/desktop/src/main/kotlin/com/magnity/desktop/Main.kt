package com.magnity.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/**
 * MagViewer Desktop (PLAN_DESKTOP.md, D0): plays the phone's temperature recordings (.mgt)
 * with the phone's own pipeline code. `MagViewer [file.mgt]` opens a file;
 * `MagViewer --snapshot in.mgt out.png [frame]` renders one frame without a window.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "--snapshot") {
        Snapshot.run(args.drop(1))
        return
    }
    application {
        val scope = rememberCoroutineScope()
        val player = remember { Player(scope) }
        LaunchedEffect(Unit) { args.firstOrNull()?.let { player.open(File(it)) } }
        val state = rememberWindowState(width = 1280.dp, height = 820.dp)
        /** The window, for the open dialog from a key press (the key handler is outside its scope). */
        val owner = remember { arrayOfNulls<Frame>(1) }
        Window(
            onCloseRequest = ::exitApplication,
            title = player.file?.let { "${it.file.name} — ${S.appName}" } ?: S.appName,
            state = state,
            onKeyEvent = { e ->
                if (e.type != KeyEventType.KeyDown) return@Window false
                when {
                    e.key == Key.O && e.isCtrlPressed -> { chooseFile(owner[0])?.let(player::open); true }
                    e.key == Key.Spacebar -> { if (player.file != null) player.playing = !player.playing; true }
                    e.key == Key.DirectionLeft -> { player.step(-1); true }
                    e.key == Key.DirectionRight -> { player.step(1); true }
                    e.key == Key.MoveHome -> { player.step(-Int.MAX_VALUE / 2); true }
                    e.key == Key.MoveEnd -> { player.step(Int.MAX_VALUE / 2); true }
                    else -> false
                }
            },
        ) {
            owner[0] = window
            MaterialTheme(colorScheme = darkColorScheme()) {
                App(player) { chooseFile(window)?.let(player::open) }
            }
        }
    }
}

/** The system's open dialog, starting in the last folder; .mgt only. */
private fun chooseFile(owner: Frame?): File? {
    val d = FileDialog(owner, S.openTitle, FileDialog.LOAD)
    Settings.lastDir?.let { d.directory = it }
    d.setFilenameFilter { _, name -> name.endsWith(".${MgtFile.EXT}", ignoreCase = true) }
    d.file = "*.${MgtFile.EXT}"                 // Windows ignores the filter, takes a pattern
    d.isVisible = true
    val name = d.file ?: return null
    return File(d.directory, name)
}
