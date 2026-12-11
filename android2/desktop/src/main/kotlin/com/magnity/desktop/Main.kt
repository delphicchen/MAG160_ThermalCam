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
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/**
 * LibreTherm Desktop (PLAN_DESKTOP.md, D0): plays the phone's temperature recordings (.mgt)
 * with the phone's own pipeline code, and shows / records the cameras (Live.kt).
 * `LibreTherm [file.mgt]` opens a file, `LibreTherm --camera <# | file.mgt>` starts on a camera;
 * `LibreTherm --snapshot in.mgt out.png [frame]` renders one frame without a window.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "--snapshot") {
        Snapshot.run(args.drop(1))
        return
    }
    if (args.firstOrNull() == "--live-snapshot") {
        Snapshot.live(args.drop(1))
        return
    }
    application {
        val scope = rememberCoroutineScope()
        val player = remember { Player(scope) }
        LaunchedEffect(Unit) {
            when (val a = args.firstOrNull()) {
                null -> {}
                // `--camera <# | file.mgt>`: start on a camera (the --live-snapshot list's
                // number) or a recording replayed as one
                "--camera" -> args.getOrNull(1)?.let { c ->
                    if (c.endsWith(".${MgtFile.EXT}")) player.startLive(c) { ReplaySource(File(c)) }
                    else if (c == "mag160") player.startLive("MAG160") { Mag160Source() }
                    else player.startLive("camera $c") {
                        val (d, f) = UvcSource.candidates()[c.toInt()]
                        UvcSource(d, f)
                    }
                }
                else -> player.open(File(a))
            }
        }
        val state = rememberWindowState(width = 1280.dp, height = 820.dp)
        /** The window, for the open dialog from a key press (the key handler is outside its scope). */
        val owner = remember { arrayOfNulls<Frame>(1) }
        val icon = remember {
            val png = Thread.currentThread().contextClassLoader.getResourceAsStream("icon.png")!!.use { it.readBytes() }
            BitmapPainter(org.jetbrains.skia.Image.makeFromEncoded(png).toComposeImageBitmap())
        }
        Window(
            icon = icon,
            // a recording running is closed (its frame count written) before the app goes
            onCloseRequest = { player.stopLive(); exitApplication() },
            title = player.file?.let { "${it.file.name} — ${S.appName}" }
                ?: player.live?.let { "${it.label} — ${S.appName}" } ?: S.appName,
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
                App(player, onOpen = { chooseFile(window)?.let(player::open) },
                    onRecordDir = { chooseDir()?.let { Settings.recordDir = it.path } })
            }
        }
    }
}

/** A folder for the recordings (AWT's dialog can't pick folders on Windows; Swing's can). */
private fun chooseDir(): File? {
    val c = javax.swing.JFileChooser(Settings.recordDir)
    c.dialogTitle = S.recordFolderTitle
    c.fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
    return if (c.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) c.selectedFile else null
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
