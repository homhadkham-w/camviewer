package com.example.camview

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 48, 48, 48)
        }

        root.addView(TextView(this).apply {
            text = "CamViewer"
            textSize = 28f
        })

        root.addView(TextView(this).apply {
            text = "\nมือถือ: เปิดโหมดกล้อง จะแสดงที่อยู่ IP และรหัส PIN"
        })
        root.addView(Button(this).apply {
            text = "โหมดกล้อง (ใช้บนมือถือ)"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, CameraActivity::class.java))
            }
        })

        root.addView(TextView(this).apply {
            text = "\nแท็บเล็ต: ใส่ IP และ PIN ที่เห็นบนมือถือ (ต้องอยู่ Wi-Fi หรือฮอตสปอตเดียวกัน)"
        })
        val ip = EditText(this).apply {
            hint = "IP ของมือถือ เช่น 192.168.43.1"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(getPreferences(MODE_PRIVATE).getString("ip", ""))
        }
        val pin = EditText(this).apply {
            hint = "PIN 6 หลัก"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(getPreferences(MODE_PRIVATE).getString("pin", ""))
        }
        root.addView(ip)
        root.addView(pin)
        root.addView(Button(this).apply {
            text = "โหมดจอ (ใช้บนแท็บเล็ต)"
            setOnClickListener {
                val ipText = ip.text.toString().trim()
                val pinText = pin.text.toString().trim()
                if (ipText.isEmpty() || pinText.isEmpty()) {
                    Toast.makeText(this@MainActivity, "กรอก IP และ PIN ก่อน", Toast.LENGTH_SHORT).show()
                } else {
                    getPreferences(MODE_PRIVATE).edit().putString("ip", ipText).putString("pin", pinText).apply()
                    startActivity(
                        Intent(this@MainActivity, ViewerActivity::class.java)
                            .putExtra("ip", ipText)
                            .putExtra("pin", pinText)
                    )
                }
            }
        })

        setContentView(root)
    }
}
