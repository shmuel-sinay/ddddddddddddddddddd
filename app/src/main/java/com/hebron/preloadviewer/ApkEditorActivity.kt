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
 * element in its manifest) and save the result.
 *
 * The saved file is UNSIGNED. Editing the manifest invalidates whatever
 * signature the original APK had, and Android refuses to install an APK
 * whose signature doesn't match its contents. The bundled PC script
 * (tools/sign-edited-apk.bat) aligns and signs it with the official
 * `zipalign` / `apksigner` tools, which this app does not reimplement.
 */
class ApkEditorActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var pickButton: Button
    private var pickedApk: File? = null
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
            status.text = "נשמר. הקובץ לא חתום — יש לחתום אותו לפני ההתקנה (ראו sign-edited-apk.bat)."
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
            text = "בוחרים קובץ APK, האפליקציה מסירה ממנו את אייקון הלאנצ'ר ושומרים את הקובץ. " +
                "הקובץ שנשמר אינו חתום ולכן אי אפשר להתקין אותו ישירות — צריך להריץ עליו את " +
                "הסקריפט sign-edited-apk.bat במחשב (מיישר וחותם עם הכלים הרשמיים של גוגל)."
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

                val output = File.createTempFile("edited", ".apk", cacheDir)
                input.inputStream().use { ins ->
                    output.outputStream().use { outs ->
                        ApkRepackager.rewriteManifestAndStripSignature(ins, outs, edited)
                    }
                }
                pickedApk = input
                producedApk = output

                runOnUiThread {
                    status.text = "האייקון הוסר. בוחרים היכן לשמור את הקובץ (לא חתום)..."
                    picking = true
                    saveApk.launch("no-icon.apk")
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
