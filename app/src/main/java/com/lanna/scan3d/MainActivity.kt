package com.lanna.scan3d

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var list: ListView
    private lateinit var empty: TextView
    private var sessions: List<File> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        list = findViewById(R.id.listSessions)
        empty = findViewById(R.id.txtEmpty)

        findViewById<MaterialButton>(R.id.btnNewScan).setOnClickListener {
            startActivity(Intent(this, CaptureActivity::class.java))
        }
        list.setOnItemClickListener { _, _, pos, _ -> showActions(sessions[pos]) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        sessions = ScanStore.listSessions(this)
        val labels = sessions.map { dir ->
            val n = ScanStore.photos(dir).size
            val mb = ScanStore.photos(dir).sumOf { it.length() } / (1024 * 1024)
            "${dir.name}\n$n ภาพ • $mb MB"
        }
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        empty.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showActions(dir: File) {
        val items = arrayOf(
            "แชร์ไฟล์ ZIP (Quick Share / Drive / LINE)",
            "บันทึก ZIP ลงโฟลเดอร์ Download",
            "สแกนต่อ (เติมช่องที่ขาด)",
            "ลบชุดนี้"
        )
        AlertDialog.Builder(this)
            .setTitle(dir.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> export(dir, share = true)
                    1 -> export(dir, share = false)
                    2 -> startActivity(
                        Intent(this, CaptureActivity::class.java)
                            .putExtra(CaptureActivity.EXTRA_SESSION, dir.absolutePath)
                    )
                    3 -> confirmDelete(dir)
                }
            }
            .show()
    }

    private fun export(dir: File, share: Boolean) {
        if (ScanStore.photos(dir).isEmpty()) {
            Toast.makeText(this, "ชุดนี้ยังไม่มีภาพ", Toast.LENGTH_SHORT).show(); return
        }
        val progress = AlertDialog.Builder(this)
            .setMessage("กำลังบีบอัดไฟล์...")
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            try {
                val zip = withContext(Dispatchers.IO) { ScanStore.zipSession(this@MainActivity, dir) }
                progress.dismiss()
                if (share) {
                    ScanStore.shareZip(this@MainActivity, zip)
                } else {
                    val path = withContext(Dispatchers.IO) { ScanStore.saveToDownloads(this@MainActivity, zip) }
                    Toast.makeText(this@MainActivity, "บันทึกแล้ว: $path", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                progress.dismiss()
                Toast.makeText(this@MainActivity, "ผิดพลาด: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmDelete(dir: File) {
        AlertDialog.Builder(this)
            .setMessage("ลบ ${dir.name} ทั้งหมด?")
            .setPositiveButton("ลบ") { _, _ -> dir.deleteRecursively(); refresh() }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }
}
