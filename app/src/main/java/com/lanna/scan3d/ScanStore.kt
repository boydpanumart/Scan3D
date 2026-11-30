package com.lanna.scan3d

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ScanConfig {
    /** จำนวนระดับความสูงของกล้อง */
    const val RINGS = 3
    /** จำนวนภาพต่อ 1 รอบ (24 = ทุก 15°) */
    const val SEGMENTS = 24
    /** มุมก้มของกล้อง (องศา, ค่าลบ = ก้มลง) สำหรับวงต่ำ/กลาง/สูง */
    val RING_ELEVATION = floatArrayOf(-12f, -35f, -58f)
    /** ยอมให้คลาดจากมุมเป้าหมายได้เท่าไร */
    const val ELEVATION_TOL = 11f
    /** ความเร็วหมุนสูงสุดที่ยอมให้ถ่าย (องศา/วินาที) ป้องกันภาพเบลอ */
    const val MAX_SPEED_DEG_S = 22f
    /** เว้นระยะระหว่างภาพขั้นต่ำ */
    const val MIN_INTERVAL_MS = 650L

    val RING_NAMES = arrayOf("ต่ำ", "กลาง", "สูง")
}

object ScanStore {
    private val nameRegex = Regex("""r(\d)_s(\d{2})_\d+\.jpg""")

    fun root(ctx: Context): File =
        File(ctx.getExternalFilesDir(null), "scans").apply { mkdirs() }

    fun newSession(ctx: Context): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(root(ctx), "scan_$stamp").apply { mkdirs() }
    }

    fun listSessions(ctx: Context): List<File> =
        root(ctx).listFiles { f -> f.isDirectory }?.sortedByDescending { it.name } ?: emptyList()

    fun photos(dir: File): List<File> =
        dir.listFiles { f -> f.extension.equals("jpg", true) }?.sortedBy { it.name } ?: emptyList()

    /** อ่านชื่อไฟล์เดิมเพื่อกู้สถานะวงแหวน (ใช้ตอน "สแกนต่อ") */
    fun restoreCaptured(dir: File): Array<BooleanArray> {
        val arr = Array(ScanConfig.RINGS) { BooleanArray(ScanConfig.SEGMENTS) }
        photos(dir).forEach { f ->
            nameRegex.matchEntire(f.name)?.let { m ->
                val r = m.groupValues[1].toInt()
                val s = m.groupValues[2].toInt()
                if (r in 0 until ScanConfig.RINGS && s in 0 until ScanConfig.SEGMENTS) arr[r][s] = true
            }
        }
        return arr
    }

    /** บีบอัดชุดภาพเป็น ZIP ไว้ใน cache/exports */
    fun zipSession(ctx: Context, dir: File): File {
        val outDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val out = File(outDir, "${dir.name}.zip")
        ZipOutputStream(out.outputStream().buffered()).use { zos ->
            // ภาพ JPEG บีบอัดแล้ว จึงเก็บแบบ STORED-level เพื่อความเร็ว
            zos.setLevel(0)
            photos(dir).forEach { f ->
                zos.putNextEntry(ZipEntry("${dir.name}/${f.name}"))
                FileInputStream(f).use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return out
    }

    fun shareZip(ctx: Context, zip: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", zip)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, "ส่งชุดภาพไปยัง..."))
    }

    /** คัดลอก ZIP ไปโฟลเดอร์ Download/Scan3D (ต่อสาย USB แล้วก๊อปไป PC ได้เลย) */
    fun saveToDownloads(ctx: Context, zip: File): String {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, zip.name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Scan3D")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("สร้างไฟล์ใน Downloads ไม่ได้")
        resolver.openOutputStream(uri)?.use { os -> zip.inputStream().use { it.copyTo(os) } }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "Download/Scan3D/${zip.name}"
    }
}
