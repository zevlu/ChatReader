package com.example.chatreader

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast

/**
 * B1（2026-12-23）：輸入法自己不能跳出權限詢問，所以語音鍵盤沒有權限時開這個透明畫面來問，
 * 問完就關掉，回到原本的 App。
 * 12/24 B5：也用來問「讀取相片」（iOS 模擬的「讀截圖」要讀相簿最新一張截圖）。
 * 要問哪個權限放在 EXTRA_PERM；沒給就問麥克風。
 */
class MicPermissionActivity : Activity() {

    companion object {
        const val EXTRA_PERM = "perm"
    }

    private val perm by lazy { intent.getStringExtra(EXTRA_PERM) ?: Manifest.permission.RECORD_AUDIO }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
            finish()
            return
        }
        requestPermissions(arrayOf(perm), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        val isMic = perm == Manifest.permission.RECORD_AUDIO
        val msg = when {
            isMic && ok -> "已允許麥克風，回到輸入框點麥克風就能說話"
            isMic -> "沒有允許麥克風，語音鍵盤不能用"
            ok -> "已允許讀取相片，回到鍵盤點「讀截圖」"
            else -> "沒有允許讀取相片（要選「全部允許」），iOS 模擬不能讀截圖"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }
}
