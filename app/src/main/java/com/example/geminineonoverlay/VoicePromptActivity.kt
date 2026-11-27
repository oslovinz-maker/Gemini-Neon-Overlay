package com.example.geminineonoverlay

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import java.util.Locale

class VoicePromptActivity : Activity() {

    companion object {
        const val EXTRA_RECOGNIZED_TEXT = "extra_recognized_text"
        const val REQUEST_SPEECH = 202
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Parle maintenant...")
        }

        try {
            startActivityForResult(intent, REQUEST_SPEECH)
        } catch (_: Exception) {
            sendTextToService(null)
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQUEST_SPEECH) {
            val text = if (resultCode == RESULT_OK && data != null) {
                data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                    ?.trim()
            } else {
                null
            }
            sendTextToService(text)
        }
        finish()
    }

    private fun sendTextToService(text: String?) {
        val serviceIntent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_HANDLE_USER_TEXT
            putExtra(EXTRA_RECOGNIZED_TEXT, text ?: "")
        }
        startService(serviceIntent)
    }
}
