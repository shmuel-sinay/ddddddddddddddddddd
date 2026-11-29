package com.hebron.preloadviewer

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.zip.ZipFile

/**
 * Hidden "עריכת APK" screen: pick an .apk file, remove its launcher icon
 * (every <category android:name="android.intent.category.LAUNCHER"/>
 * element in its manifest), then align and sign the result with a key kept
 * on this device (AndroidKeyStore) — entirely on-device, no computer needed.
 *
 * The produced APK is signed with a NEW key generated the first time this
 * screen is used (not the original app's key), so it installs as a fresh
 * app, side by side with — not updating — the original.
 */
class ApkEditorActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var pickButton: Button
    private var producedApk: File? = null
    private var picking = false

    private val pickApk = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) processApk(uri)
    }

    private val saveApk = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")
    ) { uri ->
        picking = false
        val produced = producedApk
        if (uri == null || produced == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { out -> produced.inputStream().use { it.copyTo(out) } }
            status.text = "נשמר. מוכן להתקנה (חתום ומיושר)."
            Toast.makeText(this, "נשמר", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            status.text = "השמירה נכשלה: ${e.message}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "עריכת APK — הסרת אייקון"

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "עריכת APK — הסרת אייקון"
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })

        root.addView(TextView(this).apply {
            text = "בוחרים קובץ APK, האפליקציה מסירה ממנו את אייקון הלאנצ'ר, מיישרת וחותמת " +
                "אותו מחדש במפתח ששמור במכשיר הזה (לא במפתח של האפליקציה המקורית) — " +
                "ושומרים את הקובץ המוכן להתקנה. הכול קורה כאן, בלי מחשב. " +
                "מכיוון שהחתימה שונה מהמקורית, ההתקנה תהיה כאפליקציה נפרדת, לא עדכון."
            textSize = 13f
            setPadding(0, (8 * dp).toInt(), 0, (16 * dp).toInt())
        })

        status = TextView(this).apply { textSize = 14f }
        root.addView(status)

        pickButton = Button(this).apply {
            text = "בחר קובץ APK"
            setPadding(0, (16 * dp).toInt(), 0, 0)
            setOnClickListener {
                pickApk.launch(arrayOf("application/vnd.android.package-archive", "*/*"))
            }
        }
        root.addView(pickButton)

        setContentView(root)
    }

    private fun processApk(uri: Uri) {
        status.text = "מעבד..."
        pickButton.isEnabled = false
        Thread {
            try {
                val input = File.createTempFile("picked", ".apk", cacheDir)
                contentResolver.openInputStream(uri)?.use { ins -> input.outputStream().use { ins.copyTo(it) } }
                    ?: throw Exception("לא ניתן לקרוא את הקובץ")

                val manifestBytes = ZipFile(input).use { zf ->
                    val e = zf.getEntry("AndroidManifest.xml") ?: throw Exception("לא נמצא AndroidManifest.xml בקובץ")
                    zf.getInputStream(e).readBytes()
                }
                val edited = ManifestEditor.removeLauncherIcon(manifestBytes)

                runOnUiThread { status.text = "האייקון הוסר. חותם..." }

                val unsigned = File.createTempFile("unsigned", ".apk", cacheDir)
                input.inputStream().use { ins ->
                    unsigned.outputStream().use { outs -> ApkRepackager.rewriteManifestAndStripSignature(ins, outs, edited) }
                }

                val aligned = File.createTempFile("aligned", ".apk", cacheDir)
                unsigned.inputStream().use { ins -> aligned.outputStream().use { outs -> ApkZipAligner.align(ins, outs) } }

                val signed = File.createTempFile("signed", ".apk", cacheDir)
                ApkV2Signer.sign(aligned, signed, SigningKey.privateKey(), SigningKey.certificate())

                producedApk = signed

                runOnUiThread {
                    status.text = "מוכן. בוחרים היכן לשמור את הקובץ החתום..."
                    picking = true
                    saveApk.launch("no-icon-signed.apk")
                }
            } catch (e: ManifestEditor.NoLauncherIconFoundException) {
                runOnUiThread { status.text = "לא נמצא אייקון לאנצ'ר בקובץ הזה (ייתכן שכבר הוסר)" }
            } catch (e: Exception) {
                runOnUiThread { status.text = "העיבוד נכשל: ${e.message}" }
            } finally {
                runOnUiThread { pickButton.isEnabled = true }
            }
        }.start()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !picking) finishAffinity()
    }
}
