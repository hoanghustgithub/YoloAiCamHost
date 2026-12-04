package com.tontonyuta.yoloaicam

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

class RoleSelectActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FORCE_CHOOSE = "force_choose"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val roleManager = AppRoleManager(this)
        val forceChoose = intent.getBooleanExtra(EXTRA_FORCE_CHOOSE, false)
        if (!forceChoose) {
            when (roleManager.getRole()) {
                AppRole.HOST -> {
                    startActivity(Intent(this, MainActivity::class.java))
                    finish()
                    return
                }
                AppRole.USER -> {
                    startActivity(Intent(this, ViewerActivity::class.java))
                    finish()
                    return
                }
                AppRole.NONE -> Unit
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF09090B.toInt())
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "YOLO AI Cam"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFFF4F4F5.toInt())
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Máy nào cũng có thể làm Host hoặc Xem 1 Camera\n(Chuyển đổi 1 chạm bất cứ lúc nào)"
            textSize = 14f
            setTextColor(0xFFA1A1AA.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 56)
        }

        val btnHost = MaterialButton(this).apply {
            text = "🖥️  MÁY HOST (Đặt ở nhà)\nKết nối Camera Dahua, chạy AI YOLO & phát Online"
            textSize = 14f
            setTextColor(0xFFE0E7FF.toInt())
            setBackgroundColor(0xFF312E81.toInt())
            cornerRadius = 28
            setPadding(32, 36, 32, 36)
            isAllCaps = false
            setOnClickListener {
                roleManager.setRole(AppRole.HOST)
                startActivity(Intent(this@RoleSelectActivity, MainActivity::class.java))
                finish()
            }
        }

        val spacer = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(1, 32)
        }

        val btnUser = MaterialButton(this).apply {
            text = "📱  MÁY USER (Mang theo)\nXem Live, xoay PTZ & điều khiển Host từ mọi nơi"
            textSize = 14f
            setTextColor(0xFFD1FAE5.toInt())
            setBackgroundColor(0xFF064E3B.toInt())
            cornerRadius = 28
            setPadding(32, 36, 32, 36)
            isAllCaps = false
            setOnClickListener {
                roleManager.setRole(AppRole.USER)
                startActivity(Intent(this@RoleSelectActivity, ViewerActivity::class.java))
                finish()
            }
        }

        val matchWidth = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        root.addView(title)
        root.addView(subtitle)
        root.addView(btnHost, matchWidth)
        root.addView(spacer)
        root.addView(btnUser, matchWidth)

        setContentView(root)
    }
}
