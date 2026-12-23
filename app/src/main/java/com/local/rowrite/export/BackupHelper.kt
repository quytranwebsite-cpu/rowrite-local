package com.local.rowrite.export

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PageStorage
import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Backup of every note (and notebook list) into one .zip file the user keeps anywhere. */
object BackupHelper {
    private const val PAGES_ENTRY = "pages.json"
    private const val META_ENTRY = "meta.json"

    data class Backup(val pages: List<NotePage>, val notebooks: List<String>)

    fun export(context: Context, pages: List<NotePage>, notebooks: List<String>): Uri? {
        val meta = JSONObject().apply {
            put("app", "QUYTM ROWRITE")
            put("version", 1)
            put("createdAt", System.currentTimeMillis())
            put("pageCount", pages.size)
            put("notebooks", JSONArray(notebooks))
        }
        val name = "QUYTM_ROWRITE_backup_${ExportHelper.stamp()}.zip"
        return ExportHelper.saveBytes(context, name, "application/zip", Environment.DIRECTORY_DOWNLOADS) { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry(META_ENTRY))
                zip.write(meta.toString(2).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(PAGES_ENTRY))
                zip.write(PageStorage.toJson(pages).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    /** Reads a backup made by [export]. Throws if the file is not a valid backup. */
    fun read(context: Context, uri: Uri): Backup {
        var pagesJson: String? = null
        var metaJson: String? = null
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val text = zip.readBytes().toString(Charsets.UTF_8)
                    when (entry.name) {
                        PAGES_ENTRY -> pagesJson = text
                        META_ENTRY -> metaJson = text
                    }
                    zip.closeEntry()
                }
            }
        } ?: throw IllegalArgumentException("Không mở được file")
        val pj = pagesJson ?: throw IllegalArgumentException("File không phải bản sao lưu QUYTM ROWRITE")
        val pages = PageStorage.fromJson(pj)
        val notebooks = mutableListOf<String>()
        metaJson?.let {
            val arr = JSONObject(it).optJSONArray("notebooks")
            if (arr != null) for (i in 0 until arr.length()) notebooks.add(arr.getString(i))
        }
        return Backup(pages, notebooks)
    }
}
