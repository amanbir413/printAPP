package com.tonerprint

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper

class SplashActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val openEditor = Runnable {
        if (!isFinishing) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        handler.postDelayed(openEditor, SPLASH_DURATION_MS)
    }

    override fun onDestroy() {
        handler.removeCallbacks(openEditor)
        super.onDestroy()
    }

    private companion object {
        const val SPLASH_DURATION_MS = 1500L
    }
}
