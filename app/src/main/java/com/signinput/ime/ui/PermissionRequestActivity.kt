package com.signinput.ime.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * 透明权限申请 Activity
 *
 * 架构说明（ARCH §13 POC-2）：
 * IME Service 内部无法直接弹出权限对话框，
 * 使用透明 Activity 方案申请 RECORD_AUDIO 权限
 */
class PermissionRequestActivity : ComponentActivity() {

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        // 通知调用方权限结果
        val resultIntent = intent
        resultIntent.putExtra(EXTRA_PERMISSION_GRANTED, isGranted)
        setResult(if (isGranted) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val permission = intent.getStringExtra(EXTRA_PERMISSION) ?: Manifest.permission.RECORD_AUDIO

        when {
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED -> {
                setResult(RESULT_OK)
                finish()
            }
            else -> {
                requestPermissionLauncher.launch(permission)
            }
        }
    }

    companion object {
        const val EXTRA_PERMISSION = "extra_permission"
        const val EXTRA_PERMISSION_GRANTED = "extra_permission_granted"
    }
}
