package com.example.quickarchive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.File

class Src(val path: String, val uri: Uri, val size: Long)
enum class Fmt(val ext: String) { ZIP("zip"), SEVENZ("7z"), TGZ("tar.gz") }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shared = sharedUris(intent)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { App(shared) } } }
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
        else -> emptyList()
    }
}

fun expand(ctx: Context, doc: DocumentFile, prefix: String, out: MutableList<Src>) {
    val name = doc.name ?: "file"
    if (doc.isDirectory) doc.listFiles().forEach { expand(ctx, it, "$prefix$name/", out) }
    else out += Src("$prefix$name", doc.uri, doc.length())
}

fun build(ctx: Context, files: List<Src>, fmt: Fmt, dest: Uri, onProgress: (Float) -> Unit) {
    val tmp = File(ctx.cacheDir, "out.tmp")
    val cr = ctx.contentResolver
    fun each(block: (Src, java.io.InputStream) -> Unit) = files.forEachIndexed { i, f ->
        cr.openInputStream(f.uri)!!.use { block(f, it) }; onProgress((i + 1f) / files.size)
    }
    when (fmt) {
        Fmt.ZIP -> ZipArchiveOutputStream(tmp).use { z ->
            each { f, ins -> z.putArchiveEntry(ZipArchiveEntry(f.path)); ins.copyTo(z); z.closeArchiveEntry() }
        }
        Fmt.TGZ -> TarArchiveOutputStream(GzipCompressorOutputStream(tmp.outputStream().buffered())).use { t ->
            t.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            t.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            each { f, ins -> t.putArchiveEntry(TarArchiveEntry(f.path).apply { size = f.size }); ins.copyTo(t); t.closeArchiveEntry() }
        }
        Fmt.SEVENZ -> SevenZOutputFile(tmp).use { s ->
            each { f, ins ->
                s.putArchiveEntry(SevenZArchiveEntry().apply { name = f.path; setHasStream(true); isDirectory = false })
                val buf = ByteArray(64 * 1024); var n: Int
                while (ins.read(buf).also { n = it } > 0) s.write(buf, 0, n)
                s.closeArchiveEntry()
            }
        }
    }
    cr.openOutputStream(dest)!!.use { o -> tmp.inputStream().use { it.copyTo(o) } }
    tmp.delete()
}

@Composable
fun App(shared: List<Uri>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val items = remember { mutableStateListOf<Src>() }
    var fmt by remember { mutableStateOf(Fmt.ZIP) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var status by remember { mutableStateOf("") }

    fun add(docs: List<DocumentFile>) = scope.launch {
        val found = withContext(Dispatchers.IO) { mutableListOf<Src>().also { l -> docs.forEach { expand(ctx, it, "", l) } } }
        items.addAll(found.filter { n -> items.none { it.uri == n.uri } })
    }

    LaunchedEffect(Unit) { if (shared.isNotEmpty()) add(shared.mapNotNull { DocumentFile.fromSingleUri(ctx, it) }) }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { u ->
        add(u.mapNotNull { DocumentFile.fromSingleUri(ctx, it) })
    }
    val pickDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        u?.let { DocumentFile.fromTreeUri(ctx, it) }?.let { add(listOf(it)) }
    }
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { dest ->
        if (dest == null) return@rememberLauncherForActivityResult
        scope.launch {
            progress = 0f; status = ""
            status = try {
                withContext(Dispatchers.IO) { build(ctx, items.toList(), fmt, dest) { progress = it } }
                "Done: ${items.size} files → ${fmt.ext}"
            } catch (e: Exception) { "Failed: ${e.message}" }
            progress = null
        }
    }

    Column(Modifier.padding(16.dp).statusBarsPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("QuickArchive", style = MaterialTheme.typography.headlineMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { pickFiles.launch(arrayOf("*/*")) }) { Text("Add files") }
            OutlinedButton(onClick = { pickDir.launch(null) }) { Text("Add folder") }
            if (items.isNotEmpty()) TextButton(onClick = { items.clear() }) { Text("Clear") }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(items, key = { it.uri.toString() }) { f ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(f.path, Modifier.weight(1f), maxLines = 1)
                    TextButton(onClick = { items.remove(f) }) { Text("✕") }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Fmt.values().forEach { FilterChip(fmt == it, { fmt = it }, { Text(".${it.ext}") }) }
        }
        progress?.let { LinearProgressIndicator(progress = { it }, Modifier.fillMaxWidth()) }
        if (status.isNotEmpty()) Text(status)
        Button(
            onClick = { saveAs.launch("archive.${fmt.ext}") },
            enabled = items.isNotEmpty() && progress == null,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Create .${fmt.ext}") }
    }
}
