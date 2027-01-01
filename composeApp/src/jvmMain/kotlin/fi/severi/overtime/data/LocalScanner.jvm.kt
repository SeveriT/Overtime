package fi.severi.overtime.data

import java.io.File
import javax.swing.JFileChooser
import javax.swing.UIManager

private val ART_NAMES = listOf("poster", "folder", "cover")
private val ART_EXTENSIONS = listOf("jpg", "jpeg", "png", "webp")

/** Finds video files under [folders] (any depth), with artwork next to them. Unreadable folders are skipped. */
actual fun scanLocalFolders(folders: List<String>): List<LocalFile> {
    val result = ArrayList<LocalFile>()
    for (root in folders.map(::File).filter { it.isDirectory }) {
        root.walkTopDown()
            .onEnter { !it.isHidden || it == root }
            .filter { it.isDirectory }
            .forEach { dir ->
                val videos = dir.listFiles()?.filter { it.isFile && it.extension.lowercase() in VIDEO_EXTENSIONS }.orEmpty()
                if (videos.isEmpty()) return@forEach
                val folderArt = findArt(dir, ART_NAMES)
                val parentArt = dir.parentFile?.takeIf { dir != root }?.let { findArt(it, ART_NAMES) }
                val relative = dir.relativeTo(root).invariantSeparatorsPath.split('/').filter { it.isNotEmpty() }
                val path = listOf(root.name) + relative
                for (video in videos) {
                    result += LocalFile(
                        path = video.absolutePath,
                        name = video.name,
                        folders = path,
                        ownArt = findArt(dir, listOf(video.nameWithoutExtension, "${video.nameWithoutExtension}-poster")),
                        folderArt = folderArt,
                        parentArt = parentArt,
                        videosInFolder = videos.size,
                    )
                }
            }
    }
    return result
}

/** Folders above the file that can name its show ("Show/Season 1/05.mkv"). */
private const val NAMING_FOLDERS = 2

actual fun localFileAt(path: String): LocalFile? {
    val video = File(path).absoluteFile
    if (!video.isFile) return null
    val dir = video.parentFile
    return LocalFile(
        path = video.path,
        name = video.name,
        folders = generateSequence(dir) { it.parentFile }.map { it.name }.filter { it.isNotEmpty() }
            .take(NAMING_FOLDERS).toList().asReversed(),
        ownArt = findArt(dir, listOf(video.nameWithoutExtension, "${video.nameWithoutExtension}-poster")),
        folderArt = findArt(dir, ART_NAMES),
        parentArt = dir.parentFile?.let { findArt(it, ART_NAMES) },
        videosInFolder = dir.listFiles()?.count { it.isFile && it.extension.lowercase() in VIDEO_EXTENSIONS } ?: 1,
    )
}

private fun findArt(dir: File, names: List<String>): String? {
    for (name in names) for (ext in ART_EXTENSIONS) {
        val file = File(dir, "$name.$ext")
        if (file.isFile) return file.toURI().toString()
    }
    return null
}

/** A system folder picker; null when cancelled. */
actual fun pickFolder(): String? {
    runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    val chooser = JFileChooser().apply {
        dialogTitle = "Add a folder with movies or series"
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
    }
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile?.absolutePath else null
}
