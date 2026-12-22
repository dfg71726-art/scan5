package com.scanlists

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.view.inputmethod.InputMethodManager
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView

    // Камера: ZXing, все форматы штрих-кодов и QR
    private var pageLoaded = false
    private var pending: String? = null

    private fun canWriteRoot(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    // запрос доступа к памяти, чтобы писать в папку TSD в корне
    private fun requestStorage() {
        if (canWriteRoot()) return
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
    }

    private fun deliver(code: String) {
        if (!pageLoaded) { pending = code; return }
        web.evaluateJavascript("window.onCameraCode&&window.onCameraCode(${JSONObject.quote(code)})", null)
    }

    // Камера: ZXing, все форматы штрих-кодов и QR
    private val camera = registerForActivityResult(ScanContract()) { r ->
        val code = r.contents ?: return@registerForActivityResult
        Toast.makeText(this, "Считано: $code", Toast.LENGTH_SHORT).show()
        deliver(code)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        // подстраиваемся под системный интерфейс: цвета статус-бара и навигации, светлая/тёмная тема
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val header = 0xFF05070F.toInt()
        val page = header
        window.statusBarColor = header
        window.navigationBarColor = page
        web.setBackgroundColor(page)
        WindowCompat.getInsetsController(window, web).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                pending?.let { deliver(it) }
                pending = null
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/index.html")
        web.requestFocus()
        requestStorage()
    }

    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    inner class Bridge {
        // прячет экранную клавиатуру (режим сканера: ввод идёт от аппаратного сканера)
        @JavascriptInterface
        fun hideKb() {
            this@MainActivity.runOnUiThread(Runnable {
                val imm: InputMethodManager? = this@MainActivity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(this@MainActivity.web.windowToken, 0)
            })
        }

        @JavascriptInterface
        fun scanCamera() {
            runOnUiThread {
                camera.launch(
                    ScanOptions()
                        .setPrompt("Наведите на штрих-код или QR-код")
                        .setBeepEnabled(true)
                        .setOrientationLocked(false)
                )
            }
        }

        // удаляет файл списка (и из TSD в корне, и из Download/TSD)
        @JavascriptInterface
        fun deleteTxt(name: String): String {
            var done = false
            try {
                val f = File(File(Environment.getExternalStorageDirectory(), "TSD"), name)
                if (f.exists() && f.delete()) done = true
            } catch (e: Exception) { }
            try {
                val rel = Environment.DIRECTORY_DOWNLOADS + "/TSD/"
                val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val uri: Uri? = contentResolver.query(
                    base, arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                    arrayOf(name, rel), null
                )?.use { c -> if (c.moveToFirst()) ContentUris.withAppendedId(base, c.getLong(0)) else null }
                if (uri != null) {
                    val n: Int = this@MainActivity.contentResolver.delete(uri, null, null)
                    if (n > 0) done = true
                }
            } catch (e: Exception) { }
            return if (done) "ok" else "none"
        }

        @JavascriptInterface
        fun saveTxt(name: String, text: String): String {
            if (canWriteRoot()) {
                try {
                    val dir = File(Environment.getExternalStorageDirectory(), "TSD")
                    dir.mkdirs()
                    File(dir, name).writeText(text, Charsets.UTF_8)
                    return "root"
                } catch (e: Exception) { /* упадём в запасной вариант ниже */ }
            }
            return try {
                val rel = Environment.DIRECTORY_DOWNLOADS + "/TSD/"
                val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                // если файл уже есть — перезаписываем его, а не создаём копию
                val found: Uri? = contentResolver.query(
                    base, arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                    arrayOf(name, rel), null
                )?.use { c -> if (c.moveToFirst()) ContentUris.withAppendedId(base, c.getLong(0)) else null }
                val uri = found ?: contentResolver.insert(base, ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, rel)
                })!!
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                "dl"
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Ошибка сохранения", Toast.LENGTH_LONG).show() }
                "error"
            }
        }
    }
}
