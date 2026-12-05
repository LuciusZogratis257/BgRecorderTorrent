package com.bgrecorder

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import android.widget.Button
import android.widget.Toast

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val btn = Button(this)
        btn.text = "Iniciar Grabación en Segundo Plano"
        btn.setOnClickListener {
            Toast.makeText(this, "Grabación iniciada", Toast.LENGTH_SHORT).show()
        }
        setContentView(btn)
    }
}
