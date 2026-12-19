package com.jarvis.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.telecom.TelecomManager
import android.util.Log
import android.speech.tts.TextToSpeech
import android.provider.ContactsContract
import android.net.Uri
import java.util.Locale

class IncomingCallReceiver : BroadcastReceiver() {

    companion object {
        private var lastState = TelephonyManager.CALL_STATE_IDLE
        private var incomingNumber: String? = null
        private var tts: TextToSpeech? = null

        fun initTts(context: Context) {
            if (tts == null) {
                tts = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.language = Locale("hi", "IN")
                    }
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return

        val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

        val state = when (stateStr) {
            TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
            TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
            else -> return
        }

        if (lastState == TelephonyManager.CALL_STATE_IDLE && state == TelephonyManager.CALL_STATE_RINGING) {
            // New incoming call
            incomingNumber = number
            val name = resolveContactName(context, number)
            val speakText = if (name != null) {
                "$name se call aa raha hai"
            } else if (!number.isNullOrBlank()) {
                "Unknown number $number se call aa raha hai"
            } else {
                "Call aa raha hai"
            }

            initTts(context)
            tts?.speak(speakText, TextToSpeech.QUEUE_FLUSH, null, "incoming_call")

            // Broadcast to MainActivity if running
            val i = Intent("com.jarvis.companion.INCOMING_CALL")
            i.setPackage(context.packageName)
            i.putExtra("name", name ?: "Unknown")
            i.putExtra("number", number ?: "")
            context.sendBroadcast(i)
        }

        lastState = state
    }

    private fun resolveContactName(context: Context, number: String?): String? {
        if (number.isNullOrBlank()) return null
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else null
            }
        } catch (e: Exception) {
            null
        }
    }

    // Best-effort reject. May not work on all Android versions without being default dialer.
    fun tryRejectCall(context: Context): Boolean {
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                telecom?.endCall() ?: false
            } else {
                false
            }
        } catch (e: Exception) {
            Log.e("ULTRON", "Reject failed: ${e.message}")
            false
        }
    }
}
