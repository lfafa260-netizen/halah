package com.halah.vxpemu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

class AboutActivity : AppCompatActivity() {

    companion object {
        const val GITHUB_URL = "https://github.com/lfafa260-netizen/halah"
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "-"
        } catch (e: Exception) {
            "-"
        }
        findViewById<TextView>(R.id.versionText).text = "Versi $versionName"

        val diag = buildString {
            appendLine("Aplikasi : Halah VXP Emulator")
            appendLine("Versi    : $versionName")
            appendLine("Android  : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Perangkat: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABI      : ${Build.SUPPORTED_ABIS.firstOrNull() ?: "-"}")
            append("Repo     : $GITHUB_URL")
        }
        findViewById<TextView>(R.id.diagText).text = diag

        findViewById<MaterialButton>(R.id.btnCopyDiag).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("diagnostik halah-vxp", diag))
            Toast.makeText(this, "Info diagnostik disalin", Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btnGithub).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)))
            } catch (e: Exception) {
                Toast.makeText(this, "Tidak bisa membuka browser: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<MaterialButton>(R.id.btnBack).setOnClickListener {
            finish()
        }
    }
}
