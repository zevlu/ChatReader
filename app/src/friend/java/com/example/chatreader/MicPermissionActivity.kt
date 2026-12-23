package com.example.chatreader

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast

/**
 * B1（2026-12-23）：輸入法自己不能跳出「允許麥克風」，所以語音鍵盤沒有權限時開這個透明畫面來問，
 * 問完就關掉，回到原本的 App。
 */
class MicPermissionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            finish()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        Toast.makeText(
            this,
            if (ok) "已允許麥克風，回到輸入框點 🎤 就能說話" else "沒有允許麥克風，語音鍵盤不能用",
            Toast.LENGTH_LONG,
        ).show()
        finish()
    }
}
