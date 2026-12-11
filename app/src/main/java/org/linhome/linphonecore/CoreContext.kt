/*
 * Copyright (c) 2010-2020 Belledonne Communications SARL.
 *
 * This file is part of linhome-android
 * (see https://www.linhome.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linhome.linphonecore


import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_PHONE_STATE
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.PowerManager
import android.os.Vibrator
import android.telephony.TelephonyManager
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.linhome.LinhomeApplication
import org.linhome.LinhomeApplication.Companion.corePreferences
import org.linhome.R
import org.linhome.compatibility.Compatibility
import org.linhome.linphonecore.extensions.extendedAccept
import org.linhome.notifications.NotificationsManager
import org.linhome.ui.call.CallInProgressActivity
import org.linhome.ui.call.CallIncomingActivity
import org.linhome.ui.call.CallOutgoingActivity
import org.linhome.utils.DialogUtil
import org.linphone.compatibility.PhoneStateInterface
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.Config
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.GlobalState
import org.linphone.core.Player
import org.linphone.core.Reason
import org.linphone.core.RegistrationState
import org.linphone.mediastream.Log
import org.linphone.mediastream.Version
import java.io.File
import java.util.Timer
import java.util.TimerTask
import kotlin.math.abs

class CoreContext(
    val context: Context,
    coreConfig: Config,
    service: CoreService? = null,
    useAutoStartDescription: Boolean = false
) {
    var stopped = false
    val core: Core
    var closeAppUponCallFinish = false
    private var phoneStateListener: PhoneStateInterface? = null

    val appVersion: String by lazy {
        "${org.linhome.BuildConfig.VERSION_NAME} / versionCode: ${org.linhome.BuildConfig.VERSION_CODE}  (${org.linhome.BuildConfig.BUILD_TYPE})"
    }

    val sdkVersion: String by lazy {
        val sdkVersion = context.getString(R.string.linphone_sdk_version)
        val sdkBranch = context.getString(R.string.linphone_sdk_branch)
        "$sdkVersion ($sdkBranch)"
    }


    val notificationsManager: NotificationsManager by lazy {
        NotificationsManager(context)
    }

    private var overlayX = 0f
    private var overlayY = 0f
    private var callOverlay: View? = null
    private var isVibrating = false

    val coroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())


    fun gsmCallActive() : Boolean {
        return phoneStateListener?.isInCall() == true
    }

    private val listener: CoreListenerStub = object : CoreListenerStub() {

        override fun onPushNotificationReceived(core: Core, payload: String?) {
            org.linphone.core.tools.Log.i("[Context] Push notification received: $payload")
        }

        override fun onGlobalStateChanged(core: Core, state: GlobalState, message: String) {
            Log.i("[Context] Global state changed [$state]")
            if (state == GlobalState.On) {
                // Doorbell-IC: registreringen ska gälla ett år (push väcker appen); annars SDK-standard 3600 s
                // och telefonen blir onåbar om Android stänger appen i bakgrunden.
                core.accountList.forEach { account ->
                    if (account.params.expires < 31536000) {
                        Log.i("[Context] expires ${account.params.expires} -> 31536000 for ${account.params.identityAddress?.asStringUriOnly()}")
                        account.params = account.params.clone().also { it.expires = 31536000 }
                    }
                }
                Log.d("[Context] Configuration is \n : ${core.config.dump()}")
                reAssertKeepAliveForegroundServiceAfterStartup()
                fetchServerSettings()
            }
        }

        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State,
            message: String
        ) {
            Log.i("[Context] Call state changed [$state]")
            // Doorbell-IC: inget samtal får hänga kvar och blockera intercomen:
            // längst 5 minuter, och läggs på efter 1 minut utan ljud åt något håll.
            if (state == Call.State.StreamsRunning) watchCall(call)
            if (state == Call.State.IncomingReceived) {

                if (core.callsNb > 1) {
                    // Doorbell-IC: trycker man igen på samma intercom avslutas det gamla samtalet och det nya ringer.
                    val same = core.calls.filter { it != call &&
                            it.remoteAddress.username == call.remoteAddress.username &&
                            it.remoteAddress.domain == call.remoteAddress.domain }
                    if (same.isNotEmpty()) {
                        Log.i("[Context] new call from same device -> ending previous call")
                        same.forEach { it.terminate() }
                    } else {
                        call.decline(Reason.Busy)
                        return
                    }
                }

                if (gsmCallActive()) {
                    Log.w("[Context] Receiving a Linhome call while a GSM call is active")
                }

                if (core.callsNb == 1 && corePreferences.vibrateWhileIncomingCall) {
                    val audioManager =
                        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    if ((audioManager.ringerMode == AudioManager.RINGER_MODE_VIBRATE ||
                                audioManager.ringerMode == AudioManager.RINGER_MODE_NORMAL)
                    ) {
                        val vibrator =
                            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                        if (vibrator.hasVibrator()) {
                            Log.i("[Context] Starting incoming call vibration")
                            Compatibility.vibrate(vibrator)
                            isVibrating = true
                        }
                    }
                }

                val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!powerManager.isInteractive) {
                    // Screen is off: acquire a wake lock to turn screen on so the notification's
                    // full-screen intent will be honored by the system.
                    // Do NOT call onIncomingReceived() here — on Android 16+ direct startActivity
                    // from background creates an invisible activity (BAL_BLOCK) that conflicts
                    // with the notification's full-screen intent launch.
                    @Suppress("DEPRECATION")
                    val wakeLock = powerManager.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "linhome:incoming_call"
                    )
                    wakeLock.acquire(10000)
                    Log.i("[Context] Screen was off, acquired wake lock for incoming call")
                } else if (Version.sdkStrictlyBelow(Version.API24_NOUGAT_70) || LinhomeApplication.someActivityRunning) {
                    onIncomingReceived(call)
                }

                if (corePreferences.autoAnswerEnabled) {
                    val autoAnswerDelay = corePreferences.autoAnswerDelay
                    if (autoAnswerDelay == 0) {
                        Log.w("[Context] Auto answering call immediately")
                        answerCall(call)
                    } else {
                        val timer = Timer("Auto answer scheduler")
                        Log.i("[Context] Scheduling auto answering in $autoAnswerDelay milliseconds")
                        timer.schedule(object : TimerTask() {
                            override fun run() {
                                Log.w("[Context] Auto answering call")
                                answerCall(call)
                            }
                        }, autoAnswerDelay.toLong())
                    }
                }
            } else if (state == Call.State.OutgoingInit || state == Call.State.OutgoingProgress) {
                onOutgoingStarted(call)
            } else if (state == Call.State.Connected) {
                if (isVibrating) {
                    Log.i("[Context] Stopping vibration")
                    val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    vibrator.cancel()
                    isVibrating = false
                }

                onCallStarted(call)
            } else if (state == Call.State.End || state == Call.State.Error || state == Call.State.Released) {
                if (core.callsNb == 0) {
                    if (isVibrating) {
                        Log.i("[Context] Stopping vibration")
                        val vibrator =
                            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                        vibrator.cancel()
                        isVibrating = false
                    }

                    removeCallOverlay()
                }
            }
            if (state == Call.State.Error && call.callLog?.dir == Call.Dir.Outgoing) {
                GlobalScope.launch(context = Dispatchers.Main) {
                    delay(250)
                    DialogUtil.error("unable_to_call_device")
                }
            }
        }
    }

    init {
        if (service != null) {
            org.linphone.core.tools.Log.i("[Context] Starting foreground service")
            notificationsManager.startForegroundToKeepAppAlive(service, useAutoStartDescription)
        }
        core = Factory.instance().createCoreWithConfig(coreConfig, context)
        stopped = false
        Log.i("[Context] Ready")
    }


    companion object {
        const val PROVISIONING_ME = "https://flexisip.paasovaara.se/provisioning/me"
        const val LOG_UPLOAD = "https://flexisip.paasovaara.se/provisioning/logg"
        const val SILENCE_DB = -30f // gatuljud från intercomen ligger runt -37..-40 dB, tal över -25
    }


    // Doorbell-IC: HTTP-anrop till vår server med SIP-kontots digest-inloggning (samma ha1 som Flexisip).
    // Returnerar (svarskod, svarstext). Körs i en bakgrundstråd.
    private fun digestRequest(urlStr: String, method: String, body: ByteArray? = null,
                              headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val account = core.defaultAccount ?: core.accountList.firstOrNull() ?: return Pair(-1, "inget konto")
        val user = account.params.identityAddress?.username ?: return Pair(-1, "inget konto")
        val domain = account.params.identityAddress?.domain ?: return Pair(-1, "inget konto")
        val infos = core.authInfoList.filter { it.username == user && !it.ha1.isNullOrEmpty() }
        if (infos.isEmpty()) return Pair(-1, "ingen inloggning")
        val url = java.net.URL(urlStr)
        fun open(auth: String?): java.net.HttpURLConnection =
            (url.openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 60000
                requestMethod = method
                setRequestProperty("From", "sip:$user@$domain")
                setRequestProperty("User-Agent", core.userAgent)
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (auth != null) setRequestProperty("Authorization", auth)
            }
        // Första anropet utan kropp, bara för att få serverns utmaning (nonce)
        val first = open(null)
        first.responseCode
        val challenge = first.headerFields.entries
            .filter { it.key.equals("WWW-Authenticate", true) }.flatMap { it.value }.joinToString(", ")
        first.disconnect()
        fun attr(c: String, n: String) =
            Regex("$n=\"?([^\",]*)\"?").find(c)?.groupValues?.get(1)
        val challenges = challenge.split(Regex("(?=Digest )")).filter { it.startsWith("Digest") }
        var chosen: Pair<String, org.linphone.core.AuthInfo>? = null
        for (alg in listOf("SHA-256", "MD5")) {
            val c = challenges.firstOrNull { (attr(it, "algorithm") ?: "MD5").equals(alg, true) } ?: continue
            val ai = infos.firstOrNull { (it.algorithm ?: "MD5").equals(alg, true) } ?: continue
            chosen = Pair(c, ai); break
        }
        if (chosen == null) return Pair(-1, "ingen digest-utmaning")
        val (c, ai) = chosen
        val alg = attr(c, "algorithm") ?: "MD5"
        val md = if (alg.equals("SHA-256", true)) "SHA-256" else "MD5"
        fun h(x: String) = java.security.MessageDigest.getInstance(md).digest(x.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val realm = attr(c, "realm") ?: domain
        val nonce = attr(c, "nonce") ?: ""
        val opaque = attr(c, "opaque")
        val cnonce = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val nc = "00000001"
        val uri = url.file
        val resp = h("${ai.ha1}:$nonce:$nc:$cnonce:auth:${h("$method:$uri")}")
        val auth = "Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", " +
                "algorithm=$alg, qop=auth, nc=$nc, cnonce=\"$cnonce\", response=\"$resp\"" +
                (if (opaque != null) ", opaque=\"$opaque\"" else "")
        val conn = open(auth)
        if (body != null) {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
        }
        val code = conn.responseCode
        val text = try {
            (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
        } catch (e: Exception) { "" }
        conn.disconnect()
        return Pair(code, text)
    }

    // Doorbell-IC: hämta inställningar från servern (Account Manager /provisioning/me) med kontots
    // digest-inloggning och spara dem; de gäller fullt ut från nästa start. Körs i bakgrunden efter varje start.
    private var settingsFetched = false
    private fun fetchServerSettings() {
        if (settingsFetched) return
        settingsFetched = true
        Thread {
            try {
                val (code, xml) = digestRequest(PROVISIONING_ME, "GET",
                    headers = mapOf("X-Linphone-Provisioning" to "1"))
                Log.i("[Context] settings: /provisioning/me -> $code (${xml.length} bytes)")
                if (code != 200 || !xml.contains("<config")) { settingsFetched = false; return@Thread }
                coreThreadPost {
                    val err = core.config.loadFromXmlString(xml)
                    core.config.setString("misc", "config-uri", null)
                    core.config.sync()
                    Log.i("[Context] settings saved, takes full effect at next start (result=$err)")
                }
            } catch (e: Exception) {
                settingsFetched = false
                Log.e("[Context] settings fetch failed: $e")
            }
        }.start()
    }

    // Doorbell-IC: skicka appens loggfiler (linphone*.log i filesDir) gzip-packade till vår server, inloggad med
    // SIP-kontot. SDK:ns egen uploadLogCollection skickade alltid en tom kropp (2026-12-07), därför egen uppladdning.
    // done(lyckades, svar) anropas på huvudtråden.
    fun uploadLogs(done: ((Boolean, String) -> Unit)? = null) {
        Thread {
            var ok = false; var answer = ""
            try {
                val files = context.filesDir.listFiles { f -> f.isFile && f.name.matches(Regex("linphone.*\\.log")) }
                    ?.sortedBy { it.lastModified() } ?: emptyList()
                val buf = java.io.ByteArrayOutputStream()
                java.util.zip.GZIPOutputStream(buf).use { gz ->
                    files.forEach { f ->
                        gz.write("===== ${f.name} (${f.length()} bytes)\n".toByteArray())
                        f.inputStream().use { it.copyTo(gz) }
                    }
                }
                Log.i("[Context] uploading ${files.size} log files (${buf.size()} bytes gzip)")
                val (code, text) = digestRequest(LOG_UPLOAD, "POST", buf.toByteArray(),
                    mapOf("Content-Type" to "application/gzip"))
                ok = code == 200; answer = text.trim()
                Log.i("[Context] log upload -> $code $answer")
            } catch (e: Exception) {
                answer = e.toString()
                Log.e("[Context] log upload failed: $e")
            }
            if (done != null) android.os.Handler(android.os.Looper.getMainLooper()).post { done(ok, answer) }
        }.start()
    }


    // Doorbell-IC: övervaka ett pågående samtal (se onCallStateChanged)
    private val watchedCalls = HashSet<String>()
    private fun watchCall(call: Call) {
        val callId = call.callLog.callId ?: return
        if (!watchedCalls.add(callId)) return
        val start = System.currentTimeMillis()
        var lastSound = start
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                val c = core.calls.firstOrNull { it.callLog.callId == callId }
                if (c == null) { watchedCalls.remove(callId); return }
                val now = System.currentTimeMillis()
                val play = c.playVolume; val rec = c.recordVolume
                if (play > SILENCE_DB || rec > SILENCE_DB) lastSound = now
                when {
                    now - start > 5 * 60_000L -> { Log.i("[Context] max call duration -> terminate"); c.terminate(); return }
                    now - lastSound > 60_000L -> { Log.i("[Context] 1 min silence (play=$play rec=$rec) -> terminate"); c.terminate(); return }
                }
                if ((now - start) % 30_000L < 2_000L) Log.i("[Context] call volume play=$play rec=$rec")
                handler.postDelayed(this, 2_000L)
            }
        }
        handler.postDelayed(tick, 2_000L)
    }

    private fun coreThreadPost(r: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post { r() }
    }

    // Doorbell-IC: skicka loggen till vår egen server 45 s och 5 min efter varje start (felsökning utan att vara hemma)
    private fun scheduleLogUpload() {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        listOf(45_000L, 300_000L).forEach { delay -> handler.postDelayed({ uploadLogs() }, delay) }
    }

    fun start(isPush: Boolean = false, startService: Boolean = true) {
        Log.i("[Context] Starting")

        notificationsManager.onCoreReady()

        core.addListener(listener)
        if (isPush) {
            Log.i("[Context] Push received, assume in background")
            core.enterBackground()
        }
        core.config.setBool("net", "use_legacy_push_notification_params", true)
        // Doorbell-IC: inställningar hämtas från servern vid varje start (digest med kontots lösenord).
        // Engångslänken som telefonen provisionerades med byts mot /provisioning/me, så att ändringar
        // i Account Manager når telefonen utan ny länk eller rensning.
        val configUri = core.config.getString("misc", "config-uri", null)
        // SDK 5.4 fastnar i läget Configuring när config-uri kräver digest-inloggning (401 -> nytt försök ->
        // svaret behandlas aldrig) och registrerar då aldrig. Därför hämtar appen /provisioning/me själv
        // efter start (fetchServerSettings) och motorn får aldrig den adressen.
        if (configUri == PROVISIONING_ME) {
            Log.i("[Context] removing config-uri $configUri (fetched by the app instead)")
            core.config.setString("misc", "config-uri", null)
            core.provisioningUri = null
            core.config.sync()
        }
        core.start()
        scheduleLogUpload()

        configureCore()

        initPhoneStateListener()

        if (corePreferences.keepServiceAlive && Compatibility.hasPermission(context,
                POST_NOTIFICATIONS)) {
            org.linphone.core.tools.Log.i("[Context] Background mode setting is enabled, starting Service")
            notificationsManager.startForeground()
        }

    }

    fun stop() {
        Log.i("[Context] Stopping")

        notificationsManager.destroy()

        core.stop()
        core.removeListener(listener)
        stopped = true
    }

    private fun configureCore() {
        Log.i("[Context] Configuring Core")

        core.zrtpSecretsFile = context.filesDir.absolutePath + "/zrtp_secrets"

        initUserCertificates()

        computeUserAgent()

        // Doorbell-IC: kontroll att samtalet lever (SIP session timer, RFC 4028). Intercomen erbjuder 1800 s med
        // Min-SE 90; vi svarar 90 s med intercomen som den som frågar (refresher=uac), dvs. ny fråga var ~45:e s.
        // Svarar telefonen inte (borta, utan täckning) ska intercomen lägga på i stället för att vänta ut maxtiden.
        core.setSessionExpiresEnabled(true)
        core.setSessionExpiresValue(90)
        core.setSessionExpiresMinValue(90)
        core.setSessionExpiresRefresherValue(org.linphone.core.SessionExpiresRefresher.UAC)

        Log.i("[Context] Core configured")
    }

    private fun computeUserAgent() {
        val deviceName: String = corePreferences.deviceName
        val appName: String = context.resources.getString(R.string.app_name)
        val appVersion = org.linhome.BuildConfig.VERSION_NAME
        val userAgent = "$deviceName $appName $appVersion linphone-sdk"
        val sdkVersion = context.getString(R.string.linphone_sdk_version)
        val sdkBranch = context.getString(R.string.linphone_sdk_branch)
        val sdkUserAgent = "$sdkVersion ($sdkBranch)"
        core.setUserAgent(userAgent, sdkUserAgent)
    }

    private fun initUserCertificates() {
        val userCertsPath = context.filesDir.absolutePath + "/user-certs"
        val f = File(userCertsPath)
        if (!f.exists()) {
            if (!f.mkdir()) {
                Log.e("[Context] $userCertsPath can't be created.")
            }
        }
        core.userCertificatesPath = userCertsPath
    }

    /* Call related functions */

    fun answerCall(call: Call) {
        Log.i("[Context] Answering call $call")
        call.extendedAccept()
    }

    fun declineCall(call: Call) {
        Log.i("[Context] Declining call $call")
        call.decline(Reason.Declined)
    }

    fun terminateCall(call: Call) {
        Log.i("[Context] Terminating call $call")
        call.terminate()
    }

    fun transferCallTo(addressToCall: String) {
        val currentCall = core.currentCall ?: core.calls.first()
        if (currentCall == null) {
            Log.e("[Context] Couldn't find a call to transfer")
        } else {
            Log.i("[Context] Transferring current call to $addressToCall")
            currentCall.transfer(addressToCall)
        }
    }

    fun pixelsToDp(pixels: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            pixels,
            context.resources.displayMetrics
        )
    }

    fun createCallOverlay() {
        if (!corePreferences.showCallOverlay || callOverlay != null) {
            return
        }

        if (overlayY == 0f) overlayY = pixelsToDp(40f)
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params: WindowManager.LayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Compatibility.getOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        params.x = overlayX.toInt()
        params.y = overlayY.toInt()
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        val overlay = LayoutInflater.from(context).inflate(R.layout.call_overlay, null)

        var initX = overlayX
        var initY = overlayY
        overlay.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x - event.rawX
                    initY = params.y - event.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    val x = (event.rawX + initX).toInt()
                    val y = (event.rawY + initY).toInt()

                    params.x = x
                    params.y = y
                    windowManager.updateViewLayout(overlay, params)
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(overlayX - params.x) < 5 && abs(overlayY - params.y) < 5) {
                        core.currentCall?.also {
                            onCallStarted(it)
                        }
                    }
                    overlayX = params.x.toFloat()
                    overlayY = params.y.toFloat()
                }
                else -> false
            }
            true
        }

        callOverlay = overlay
        windowManager.addView(overlay, params)
    }

    fun removeCallOverlay() {
        if (callOverlay != null) {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager.removeView(callOverlay)
            callOverlay = null
        }
    }

    private fun reAssertKeepAliveForegroundServiceAfterStartup() {
        if (!corePreferences.keepServiceAlive || !Compatibility.hasPermission(context, POST_NOTIFICATIONS)) {
            return
        }
        coroutineScope.launch {
            delay(2000)
            if (corePreferences.keepServiceAlive && core.callsNb == 0) {
                org.linphone.core.tools.Log.i("[Context] Re-asserting keep alive foreground service notification after startup")
                notificationsManager.startForeground()
            }
        }
    }

    fun checkIfForegroundServiceNotificationCanBeRemovedAfterDelay(delayInMs: Long) {
        coroutineScope.launch {
            withContext(Dispatchers.Default) {
                delay(delayInMs)
                withContext(Dispatchers.Main) {
                    if (core.defaultAccount != null && core.defaultAccount?.state == RegistrationState.Ok) {
                        org.linphone.core.tools.Log.i("[Context] Default account is registered, cancel foreground service notification if possible")
                        notificationsManager.stopForegroundNotificationIfPossible()
                    }
                }
            }
        }
    }

    /* Start call related activities */

    private fun onIncomingReceived(call: Call) {
        val intent = Intent(context, CallIncomingActivity::class.java)
        intent.putExtra("callId", call.callLog.callId)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private fun onOutgoingStarted(call: Call) {
        val intent = Intent(context, CallOutgoingActivity::class.java)
        intent.putExtra("callId", call.callLog.callId)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private fun onCallStarted(call: Call) {
        val intent = Intent(context, CallInProgressActivity::class.java)
        intent.putExtra("callId", call.callLog.callId)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    // Player

    var sharedPlayer : Player? = null

    fun getPlayer() : Player? {
        var speakerCard: String? = null
        var earpieceCard: String? = null
        for (device in LinhomeApplication.coreContext.core.audioDevices) {
            if (device.hasCapability(AudioDevice.Capabilities.CapabilityPlay)) {
                if (device.type == AudioDevice.Type.Speaker) {
                    speakerCard = device.id
                } else if (device.type == AudioDevice.Type.Earpiece) {
                    earpieceCard = device.id
                }
            }
        }

        sharedPlayer = LinhomeApplication.coreContext.core.createLocalPlayer(
            speakerCard ?: earpieceCard,
            null,
            null
        )

        return sharedPlayer
    }

    fun initPhoneStateListener() {
        Log.i("[Context] Registering notification_phone state listener")
        if (Compatibility.hasPermission(context,READ_PHONE_STATE)) {
            try {
                phoneStateListener =
                    Compatibility.createPhoneListener(
                        context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                    )
            } catch (exception: SecurityException) {
                val hasReadPhoneStatePermission = Compatibility.hasPermission(context,READ_PHONE_STATE)
                Log.e("[Context] Failed to create phone state listener: $exception, READ_PHONE_STATE permission status is $hasReadPhoneStatePermission")
            }
        } else {
            Log.w("[Context] Can't create phone state listener, READ_PHONE_STATE permission isn't granted")
        }
    }
}
