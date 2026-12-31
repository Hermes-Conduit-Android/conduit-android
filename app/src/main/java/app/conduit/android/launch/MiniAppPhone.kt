package app.conduit.android.launch

import android.Manifest
import android.accounts.AccountManager
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.CallLog
import android.os.Build
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import app.conduit.android.data.tr
import app.conduit.android.phone.PhonePerson
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's texts, calls, call log, phone state and accounts for one open
 * mini app, from `hermes.device.sms`, `smsWatch`, `smsSend`, `callPlace`,
 * `callAnswer`, `phone`, `callLog`, `callLogAdd`, `callLogDelete` and
 * `accounts`.
 *
 * Android restricts texts and the call log to apps from a store until the
 * user allows restricted settings for Conduit, and only the default Messages
 * app may send or read picture messages; [MiniAppDevice] explains both.
 */
internal class MiniAppPhone(private val activity: Activity) {

    /** Texts in the inbox, sent box and drafts, newest first. */
    fun sms(options: JSONObject): JSONObject {
        if (options.optBoolean("mms")) throw MiniAppRefusal(tr(MMS_ROLE))
        val limit = options.optInt("limit", LIMIT).coerceIn(1, LIMIT)
        val out = JSONArray()
        val columns = arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.READ, Telephony.Sms.TYPE)
        val cursor = try {
            activity.contentResolver.query(Telephony.Sms.CONTENT_URI, columns, null, null, "${Telephony.Sms.DATE} DESC")
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs access to your texts for this. You can allow it in Settings."))
        }
        cursor?.use { c ->
            while (c.moveToNext() && out.length() < limit) {
                out.put(
                    JSONObject()
                        .put("id", c.getLong(0))
                        .put("from", c.getString(1).orEmpty())
                        .put("body", c.getString(2).orEmpty())
                        .put("date", c.getLong(3))
                        .put("read", c.getInt(4) == 1)
                        .put("sent", c.getInt(5) == Telephony.Sms.MESSAGE_TYPE_SENT),
                )
            }
        }
        return JSONObject().put("items", out)
    }

    /** Sends one text. Android's question is asked after the user's own confirmation. */
    fun sendSms(options: JSONObject): JSONObject {
        if (options.optBoolean("mms")) throw MiniAppRefusal(tr(MMS_ROLE))
        val to = PhonePerson.plainNumber(options.optString("to"))
        val text = options.optString("text")
        if (!PhonePerson.isDialable(to)) throw MiniAppRefusal(tr("That number can't be texted."))
        if (text.isEmpty()) throw MiniAppRefusal(tr("Give the message to send."))
        try {
            sendText(activity, to, text)
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs access to your texts for this. You can allow it in Settings."))
        } catch (_: IllegalArgumentException) {
            throw MiniAppRefusal(tr("That text can't be sent."))
        } catch (_: UnsupportedOperationException) {
            throw MiniAppRefusal(tr("This phone can't send texts."))
        }
        return JSONObject().put("to", to)
    }

    /** Incoming texts while the app is open on screen. The result unregisters the receiver. */
    fun watchSms(send: (JSONObject) -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull().orEmpty()
                val first = parts.firstOrNull() ?: return
                // One long text can arrive in parts: put them back together.
                send(
                    JSONObject()
                        .put("from", first.originatingAddress.orEmpty())
                        .put("body", parts.joinToString("") { it.messageBody.orEmpty() })
                        .put("date", first.timestampMillis),
                )
            }
        }
        // The incoming-text broadcast comes from the phone process, so it must be exported; the sender permission keeps other apps out.
        ContextCompat.registerReceiver(
            activity,
            receiver,
            IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION),
            Manifest.permission.BROADCAST_SMS,
            null,
            ContextCompat.RECEIVER_EXPORTED,
        )
        return { runCatching { activity.unregisterReceiver(receiver) } }
    }

    /** Places a call after the user's own confirmation. */
    fun placeCall(options: JSONObject): JSONObject {
        val number = PhonePerson.plainNumber(options.optString("number"))
        if (!PhonePerson.isDialable(number)) throw MiniAppRefusal(tr("That number can't be called."))
        try {
            activity.startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null)))
        } catch (_: ActivityNotFoundException) {
            throw MiniAppRefusal(tr("No phone app can make calls."))
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs phone access for this. You can allow it in Settings."))
        }
        return JSONObject().put("number", number)
    }

    /** Answers the ringing call or ends the call that is on. */
    fun answerCall(options: JSONObject): JSONObject {
        val telecom = activity.getSystemService(TelecomManager::class.java) ?: throw MiniAppRefusal(tr("This phone can't take calls."))
        val action = options.optString("action").ifEmpty { ANSWER }
        try {
            when (action) {
                ANSWER -> telecom.acceptRingingCall()
                END -> {
                    // endCall arrived in Android 9 (API 28); older versions have no way to end a call.
                    if (Build.VERSION.SDK_INT < 28) throw MiniAppRefusal(tr("Ending a call needs Android 9 or newer."))
                    if (!telecom.endCall()) throw MiniAppRefusal(tr("There's no call to end."))
                }
                else -> throw MiniAppRefusal(tr("Say whether to answer or end the call."))
            }
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs phone access for this. You can allow it in Settings."))
        }
        return JSONObject().put("action", action)
    }

    /** Whether a call is ringing or on, the SIM's state, the network, and the phone's own number where Android gives it. */
    fun phone(): JSONObject {
        val telephony = activity.getSystemService(TelephonyManager::class.java) ?: throw MiniAppRefusal(tr("This phone has no phone service."))
        val numbers = JSONArray()
        return try {
            @Suppress("DEPRECATION")
            telephony.line1Number?.trim()?.takeIf { it.isNotEmpty() }?.let { numbers.put(it) }
            JSONObject()
                .put("callState", callState(telephony.callState))
                .put("simState", simState(telephony.simState))
                .put("operator", telephony.networkOperatorName.orEmpty())
                .put("simOperator", telephony.simOperatorName.orEmpty())
                .put("network", networkType(telephony.dataNetworkType))
                .put("numbers", numbers)
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs phone state access for this. You can allow it in Settings."))
        }
    }

    /** The call log, newest first. */
    fun callLog(): JSONObject {
        val out = JSONArray()
        val columns = arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION)
        val cursor = try {
            activity.contentResolver.query(CallLog.Calls.CONTENT_URI, columns, null, null, "${CallLog.Calls.DATE} DESC")
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs access to your call log for this. You can allow it in Settings."))
        }
        cursor?.use { c ->
            while (c.moveToNext() && out.length() < LIMIT) {
                out.put(
                    JSONObject()
                        .put("id", c.getLong(0))
                        .put("number", c.getString(1).orEmpty())
                        .put("name", c.getString(2) ?: JSONObject.NULL)
                        .put("type", callType(c.getInt(3)))
                        .put("date", c.getLong(4))
                        .put("seconds", c.getLong(5)),
                )
            }
        }
        return JSONObject().put("items", out)
    }

    fun addCallLog(options: JSONObject): JSONObject {
        val number = PhonePerson.plainNumber(options.optString("number"))
        if (number.isEmpty()) throw MiniAppRefusal(tr("Give a number."))
        val type = when (options.optString("type")) {
            IN -> CallLog.Calls.INCOMING_TYPE
            OUT -> CallLog.Calls.OUTGOING_TYPE
            MISSED -> CallLog.Calls.MISSED_TYPE
            else -> throw MiniAppRefusal(tr("Say whether the call came in, went out or was missed."))
        }
        val values = ContentValues().apply {
            put(CallLog.Calls.NUMBER, number)
            options.optString("name").takeIf { it.isNotBlank() }?.let { put(CallLog.Calls.CACHED_NAME, it.trim().take(120)) }
            put(CallLog.Calls.TYPE, type)
            put(CallLog.Calls.DATE, options.optLong("date", System.currentTimeMillis()))
            put(CallLog.Calls.DURATION, options.optLong("seconds", 0L).coerceAtLeast(0L))
        }
        val uri = try {
            activity.contentResolver.insert(CallLog.Calls.CONTENT_URI, values)
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit can't write to your call log."))
        } ?: throw MiniAppRefusal(tr("Conduit couldn't write to your call log."))
        return JSONObject().put("id", ContentUris.parseId(uri))
    }

    fun deleteCallLog(options: JSONObject): JSONObject {
        val id = options.optString("id")
        if (id.isEmpty()) throw MiniAppRefusal(tr("Which call?"))
        val removed = try {
            activity.contentResolver.delete(CallLog.Calls.CONTENT_URI, "${CallLog.Calls._ID}=?", arrayOf(id))
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit can't change your call log."))
        }
        if (removed == 0) throw MiniAppRefusal(tr("That call isn't in your call log any more."))
        return JSONObject().put("id", id)
    }

    /** The accounts on this phone, as Android shows them to Conduit. */
    fun accounts(): JSONObject {
        val accounts = try {
            AccountManager.get(activity).accounts
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs access to accounts for this. You can allow it in Settings."))
        }
        val out = JSONArray()
        accounts.sortedBy { it.name.orEmpty() }.take(LIMIT).forEach { out.put(JSONObject().put("name", it.name.orEmpty()).put("type", it.type.orEmpty())) }
        return JSONObject().put("items", out)
    }

    private fun callState(state: Int) = when (state) {
        TelephonyManager.CALL_STATE_RINGING -> "ringing"
        TelephonyManager.CALL_STATE_OFFHOOK -> "on"
        TelephonyManager.CALL_STATE_IDLE -> "idle"
        else -> "unknown"
    }

    private fun simState(state: Int) = when (state) {
        TelephonyManager.SIM_STATE_READY -> "ready"
        TelephonyManager.SIM_STATE_ABSENT -> "none"
        TelephonyManager.SIM_STATE_PIN_REQUIRED, TelephonyManager.SIM_STATE_PUK_REQUIRED, TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "locked"
        else -> "unknown"
    }

    /** The network a data connection type stands for, by its speed. The caller holds READ_PHONE_STATE. */
    private fun networkType(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE, TelephonyManager.NETWORK_TYPE_GSM,
        TelephonyManager.NETWORK_TYPE_CDMA, TelephonyManager.NETWORK_TYPE_1xRTT, TelephonyManager.NETWORK_TYPE_IDEN -> "2g"
        TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A, TelephonyManager.NETWORK_TYPE_EVDO_B, TelephonyManager.NETWORK_TYPE_EHRPD -> "3g"
        TelephonyManager.NETWORK_TYPE_LTE -> "4g"
        TelephonyManager.NETWORK_TYPE_NR -> "5g"
        else -> "other"
    }

    private fun callType(type: Int) = when (type) {
        CallLog.Calls.INCOMING_TYPE -> IN
        CallLog.Calls.OUTGOING_TYPE -> OUT
        CallLog.Calls.MISSED_TYPE -> MISSED
        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        CallLog.Calls.BLOCKED_TYPE -> "blocked"
        else -> "other"
    }

    companion object {
        /** What a mini app is told whenever a text or picture message would need Conduit to be the default Messages app. */
        const val MMS_ROLE = "Android only lets your default Messages app send or read picture messages."

        /** Sends one text through the phone's SMS service. Replaceable in tests, which have no SMS service. */
        @Volatile
        internal var sendText: (Activity, String, String) -> Unit = { activity, to, text ->
            @Suppress("DEPRECATION")
            val manager = (if (Build.VERSION.SDK_INT >= 31) activity.getSystemService(SmsManager::class.java) else SmsManager.getDefault())
                ?: throw UnsupportedOperationException("No SMS service")
            val parts = manager.divideMessage(text)
            if (parts.size > 1) manager.sendMultipartTextMessage(to, null, parts, null, null)
            else manager.sendTextMessage(to, null, text, null, null)
        }
        private const val ANSWER = "answer"
        private const val END = "end"
        private const val IN = "in"
        private const val OUT = "out"
        private const val MISSED = "missed"
        private const val LIMIT = 200
    }
}
