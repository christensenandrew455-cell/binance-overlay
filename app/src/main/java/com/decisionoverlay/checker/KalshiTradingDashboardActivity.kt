package com.decisionoverlay.checker

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.text.InputType
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.ZoneId
import java.time.ZonedDateTime

/** Fingerprint-locked controls; the Kalshi private key stays in Vercel. */
class KalshiTradingDashboardActivity:AppCompatActivity() {
    private val bg=Color.rgb(5,7,12)
    private val muted=Color.rgb(150,164,183)
    private val white=Color.rgb(237,241,248)
    private val green=Color.rgb(66,221,139)
    private val red=Color.rgb(239,94,106)
    private val handler=Handler(Looper.getMainLooper())
    private var unlocked=false
    private var prompting=false
    private lateinit var root:LinearLayout
    private lateinit var state:TextView
    private lateinit var balance:TextView
    private lateinit var runtime:TextView
    private lateinit var balanceTitle:TextView
    private var exportBusy=false
    private var exportStatus=""
    private var pendingExportName:String?=null
    private lateinit var exportStatusLabel:TextView
    private lateinit var counts:TextView
    private lateinit var gainLabel:TextView
    private lateinit var lossLabel:TextView
    private lateinit var logs:TextView
    private lateinit var startButton:Button
    private lateinit var stopButton:Button
    private lateinit var recoveryButton:Button
    private var checkingBalance=false
    private var authorizingStart=false
    private var startRequestId=0
    private val ledger by lazy {KalshiPhoneLedger(this)}
    private val permission=registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val csvSavePicker=registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val sourceName=pendingExportName
        pendingExportName=null
        if(uri==null){reportExport("CSV not saved: save dialog cancelled");return@registerForActivityResult}
        val source=sourceName?.let{java.io.File(ledger.traceDirectory,it)}
        if(source==null||!source.isFile){reportExport("CSV not saved: recording no longer available");return@registerForActivityResult}
        exportBusy=true
        Thread({
            val result=runCatching{
                (contentResolver.openOutputStream(uri,"wt")?:error("TRACE_DOWNLOAD_FAILED")).use{
                    KalshiLivePriceTrace.copySnapshot(source,it)
                }
            }
            runOnUiThread{
                exportBusy=false
                result.fold({reportExport("CSV saved to selected location",true)},
                    {reportExport("CSV save failed: "+(it.message?:it.javaClass.simpleName))})
            }
        },"KalshiTracePickerExport").start()
    }
    private val runtimeTimer=object:Runnable{
        override fun run(){
            if(unlocked&&::runtime.isInitialized){
                val ms=KalshiPhoneTradingService.runtimeMillis()?:0L
                val seconds=ms/1000
                runtime.text="RUNTIME "+String.format(java.util.Locale.US,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60)
                handler.postDelayed(this,1000)
            }
        }
    }
    private val refreshTimer=object:Runnable {
        override fun run(){
            if(unlocked){
                refresh()
                if(!ledger.status().active&&!KalshiPhoneTradingService.isWorkerRunning()&&
                    System.currentTimeMillis()-ledger.status().updated>=60_000L)refreshKalshi(false)
                handler.postDelayed(this,3000)
            }
        }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExportName=savedInstanceState?.getString("pendingTraceExport")
        exportStatus=savedInstanceState?.getString("traceExportStatus").orEmpty()
        window.statusBarColor=bg
        window.navigationBarColor=bg
        supportActionBar?.hide()
        root=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            gravity=Gravity.CENTER
            setBackgroundColor(bg)
            setPadding(dp(20),dp(12),dp(20),dp(12))
        }
        setContentView(root)
        locked()
        handler.postDelayed({if(!isFinishing) unlock()},350)
    }
    private fun dp(i:Int)=(i*resources.displayMetrics.density).toInt()
    private fun label(value:String,size:Float=16f,color:Int=white)=TextView(this).apply {
        text=value; textSize=size; setTextColor(color); gravity=Gravity.CENTER
        setPadding(dp(5),dp(6),dp(5),dp(6))
    }
    private fun button(value:String,onTap:()->Unit)=Button(this).apply {
        text=value;isAllCaps=false;setOnClickListener {onTap()}
    }
    private fun locked(message:String="Unlock Kalshi Trader with your fingerprint") {
        unlocked=false
        handler.removeCallbacks(refreshTimer)
        root.removeAllViews()
        root.gravity=Gravity.CENTER
        root.addView(label("KALSHI",28f))
        root.addView(label(message + "\nTap here to try fingerprint again",14f,muted)
            .apply { setOnClickListener { unlock() } })
    }
    override fun onResume() {
        super.onResume()
        handler.postDelayed({if(!unlocked && !prompting && !isFinishing) unlock()},200)
    }
    private fun unlock(){
        if(unlocked||prompting||isFinishing)return
        if(BiometricManager.from(this).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG)!=BiometricManager.BIOMETRIC_SUCCESS){
            locked("Enroll a strong fingerprint in Android Settings.")
            return
        }
        prompting=true
        BiometricPrompt(this,ContextCompat.getMainExecutor(this),
            object:BiometricPrompt.AuthenticationCallback(){
                override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult){
                    super.onAuthenticationSucceeded(result)
                    prompting=false;unlocked=true;dashboard()
                }
                override fun onAuthenticationError(code:Int,message:CharSequence){
                    super.onAuthenticationError(code,message)
                    prompting=false
                    if(!unlocked)locked("Fingerprint required. Tap UNLOCK.")
                }
            }).authenticate(BiometricPrompt.PromptInfo.Builder()
                .setTitle("Kalshi Trader")
                .setSubtitle("Verify your fingerprint")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setNegativeButtonText("Cancel").build())
    }
    private fun command(action:String){
        try {
            val intent=Intent(this,KalshiPhoneTradingService::class.java).setAction(action)
            if(action==KalshiPhoneTradingService.ACTION_STOP) startService(intent)
            else ContextCompat.startForegroundService(this,intent)
            handler.postDelayed({if(unlocked)refresh()},900)
        }catch(e:Exception){
            Toast.makeText(this,"Service error: ${e.message}",Toast.LENGTH_LONG).show()
        }
    }
    private fun cancelStart(){
        startRequestId++
        authorizingStart=false
        if(!KalshiPhoneTradingService.isWorkerRunning())KalshiPhoneApi(this).clearSession()
        refresh()
    }
    private fun startDirect(){
        if(!unlocked||isFinishing||authorizingStart||checkingBalance||KalshiPhoneTradingService.isWorkerRunning()||
            ledger.status().active||ledger.status().locked)return
        val field=EditText(this).apply{
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint="Trading password";isSingleLine=true
        }
        AlertDialog.Builder(this).setTitle("Trading password").setView(field)
            .setNegativeButton("Cancel",null).setPositiveButton("Continue"){_,_->
                val password=field.text.toString();field.text.clear()
                if(password.isBlank())return@setPositiveButton
                authorizingStart=true
                val request=++startRequestId
                refresh()
                Thread({
                    val api=KalshiPhoneApi(this)
                    val attempt=runCatching{
                        api.authorizeStart(password)
                        val funds=api.balance()
                        ledger.connectionVerified(funds)
                        funds
                    }
                    runOnUiThread{
                        if(request!=startRequestId||isFinishing||!unlocked){
                            if(!KalshiPhoneTradingService.isWorkerRunning())api.clearSession()
                            return@runOnUiThread
                        }
                        if(attempt.isSuccess)chooseBudget(attempt.getOrThrow(),request)
                        else{
                            val error=attempt.exceptionOrNull()?.message.orEmpty()
                            val safe=error.takeIf{Regex("^HTTP_[0-9]{3}_[A-Z0-9_]{1,120}$").matches(it)}?:"AUTH_OR_BALANCE_FAILED"
                            ledger.log("START_AUTH_FAILED",safe)
                            cancelStart()
                            Toast.makeText(this,"Authorization or balance check failed: $safe",Toast.LENGTH_LONG).show()
                        }
                    }
                },"KalshiStartAuthorization").start()
            }.show()
    }
    private fun chooseBudget(funds:KalshiPhoneApi.Funds,request:Int){
        val maximum=minOf(funds.cashCents,funds.equityCents)
        if(maximum<=0L){ledger.log("START_REJECTED","NO_AVAILABLE_FUNDS");cancelStart();return}
        fun launchBudget(cents:Long){
            if(request!=startRequestId||!authorizingStart||isFinishing)return
            val saved=runCatching{require(cents in 1L..maximum);ledger.saveLiveSettings(cents)}
            if(saved.isFailure){
                ledger.log("START_REJECTED","INVALID_BUDGET_OR_UNRESOLVED_POSITION")
                cancelStart()
                Toast.makeText(this,"Cannot start. Check the logs.",Toast.LENGTH_LONG).show()
                return
            }
            authorizingStart=false
            command(KalshiPhoneTradingService.ACTION_START)
            refresh()
        }
        AlertDialog.Builder(this).setTitle("Trading balance")
            .setMessage("Full: ${money(maximum)} in verified spendable funds. Custom: choose an amount below that balance.")
            .setNegativeButton("Cancel"){_,_->cancelStart()}
            .setNeutralButton("Custom"){_,_->
                val amount=EditText(this).apply{
                    inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    hint="Amount in dollars";isSingleLine=true
                }
                val dialog=AlertDialog.Builder(this).setTitle("Custom trading balance")
                    .setView(amount).setNegativeButton("Cancel"){_,_->cancelStart()}
                    .setPositiveButton("Start",null).create()
                dialog.setOnCancelListener{cancelStart()}
                dialog.setOnShowListener{
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
                        val cents=runCatching{amount.text.toString().toBigDecimal().movePointRight(2).longValueExact()}.getOrNull()
                        if(cents==null||cents<=0||cents>=maximum){amount.error="Enter an amount below ${money(maximum)}";return@setOnClickListener}
                        dialog.dismiss();launchBudget(cents)
                    }
                }
                dialog.show()
            }
            .setPositiveButton("Full"){_,_->launchBudget(maximum)}
            .setOnCancelListener{cancelStart()}.show()
    }
    /** Read-only repair of a confirmed settled buy. Never starts or unlocks the trader. */
    private fun recoverSettledTrades(){
        if(!unlocked||isFinishing||checkingBalance||authorizingStart||ledger.status().active||KalshiPhoneTradingService.isWorkerRunning())return
        val targets=ledger.recoveryTargets()
        val fastTargets=ledger.pendingFastReviews()
        if(targets.isEmpty()&&fastTargets.isEmpty()){
            Toast.makeText(this,"No confirmed entry awaiting settlement recovery",Toast.LENGTH_LONG).show()
            return
        }
        val field=EditText(this).apply{
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint="Trading password";isSingleLine=true
        }
        AlertDialog.Builder(this).setTitle("Recover settled trades")
            .setMessage("Verify actual orders, fills and settlement from Kalshi. No orders will be placed. A failed-stream lock clears only after all unresolved orders are verified.")
            .setView(field).setNegativeButton("Cancel",null).setPositiveButton("Recover"){_,_->
                val password=field.text.toString();field.text.clear()
                if(password.isBlank()||ledger.status().active||KalshiPhoneTradingService.isWorkerRunning())return@setPositiveButton
                authorizingStart=true;refresh()
                Thread{
                    val api=KalshiPhoneApi(this)
                    val result=runCatching{
                        api.authorizeStart(password)
                        var n=0
                        for(ticker in fastTargets){
                            val review=api.reviewFastClaim(ticker)
                            when(review.getString("state")){
                                "NO_FILL"->{ledger.confirmFastNoOrder(ticker);n++}
                                else->error("HTTP_409_FAST_REVIEW_ORDER_EXISTS")
                            }
                        }
                        for(t in targets){
                            val recovered=api.recoverSettledEntry(t.ticker,t.orderId,t.side)
                            ledger.recordRecovered(t,recovered)
                            n++
                        }
                        ledger.updateFunds(api.balance())
                        ledger.unlockVerifiedFastReview()
                        n
                    }
                    api.clearSession()
                    val detail=result.exceptionOrNull()?.message.orEmpty().takeIf{
                        Regex("^HTTP_[0-9]{3}_[A-Z0-9_]{1,120}$").matches(it)
                    }?:"RECOVERY_REQUIRES_REVIEW"
                    if(result.isFailure)ledger.log("RECOVERY_PENDING",detail)
                    runOnUiThread{
                        authorizingStart=false
                        if(unlocked&&!isFinishing){
                            refresh()
                            Toast.makeText(this,if(result.isSuccess)"Reviewed ${result.getOrThrow()} market(s); "+if(ledger.status().locked)"lock retained" else "press Start"
                                else "Recovery pending: $detail",Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }.show()
    }
    private fun refreshKalshi(showToast:Boolean=true) {
        if(!unlocked || checkingBalance || authorizingStart) return
        checkingBalance=true
        refresh()
        Thread {
            val result=runCatching {
                val network=KalshiPhoneApi(this)
                ledger.connectionVerified(network.balance())
            }
            if(result.isFailure) {
                val detail=result.exceptionOrNull()?.message.orEmpty()
                    .replace(Regex("[^A-Za-z0-9_]"),"_").take(100).ifBlank{"UNKNOWN_ERROR"}
                if(ledger.status().active) ledger.log("REFRESH_FAILED",detail)
                else ledger.connectionFailed(detail)
            }
            runOnUiThread {
                checkingBalance=false
                if(unlocked && !isFinishing) {
                    refresh()
                    if(showToast)Toast.makeText(this,if(result.isSuccess)"Kalshi balance refreshed"
                        else "Refresh failed. Check the logs.",Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun copyLogs(){
        val summary="Kalshi Trader\nStatus: "+ledger.status().reason+"\n"+runtime.text+"\nTrading balance: "+money(ledger.liveBalance())+"\n\n"+ledger.recentEvents(true).take(180_000)
        val clipboard=getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Kalshi Trader logs",summary))
        Toast.makeText(this,"Logs copied; saving live CSV",Toast.LENGTH_SHORT).show()
        exportLiveTrace()
    }
    private fun reportExport(message:String,success:Boolean=false){
        exportStatus=message
        if(::exportStatusLabel.isInitialized)exportStatusLabel.text=message
        ledger.log(if(success)"TRACE_EXPORT" else "TRACE_EXPORT_STATUS",message)
        if(!isFinishing)Toast.makeText(this,message,Toast.LENGTH_LONG).show()
    }
    private fun pickExportLocation(source:java.io.File,filename:String,reason:String){
        reportExport("Automatic CSV save failed: "+reason+". Choose a location to save.")
        pendingExportName=source.name
        runCatching{csvSavePicker.launch(filename)}.onFailure{
            pendingExportName=null
            reportExport("CSV save picker failed: "+(it.message?:it.javaClass.simpleName))
        }
    }
    private fun exportLiveTrace(){
        if(exportBusy||pendingExportName!=null){reportExport("CSV export already in progress");return}
        val source=KalshiLivePriceTrace.latest(ledger.traceDirectory)
        if(source==null){reportExport("CSV not saved: no live recording exists. Start trading to record prices.");return}
        val filename="Kalshi-live-"+System.currentTimeMillis()+".csv"
        exportBusy=true
        reportExport("Saving live CSV…")
        if(Build.VERSION.SDK_INT<29){
            exportBusy=false
            pickExportLocation(source,filename,"Android requires a save location")
            return
        }
        Thread({
            val saved=runCatching{
                val values=android.content.ContentValues().apply{
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,filename)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"text/csv")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS+"/")
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
                }
                val uri=contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values)?:error("TRACE_DOWNLOAD_FAILED")
                try{
                    (contentResolver.openOutputStream(uri,"wt")?:error("TRACE_DOWNLOAD_FAILED")).use{
                        KalshiLivePriceTrace.copySnapshot(source,it)
                    }
                    val size=contentResolver.openFileDescriptor(uri,"r")?.use{it.statSize}?:error("TRACE_DOWNLOAD_UNREADABLE")
                    check(size>0){"TRACE_DOWNLOAD_EMPTY"}
                    check(contentResolver.update(uri,android.content.ContentValues().apply{
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)
                    },null,null)==1){"TRACE_DOWNLOAD_NOT_PUBLISHED"}
                    val actual=contentResolver.query(uri,arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)?.use{
                        if(it.moveToFirst())it.getString(0) else null
                    }?:filename
                    "Downloads/"+actual
                }catch(e:Exception){runCatching{contentResolver.delete(uri,null,null)};throw e}
            }
            runOnUiThread{
                exportBusy=false
                if(!isFinishing&&!isDestroyed)saved.fold(
                    {reportExport("CSV saved: "+it,true)},
                    {pickExportLocation(source,filename,it.message?:it.javaClass.simpleName)}
                )
            }
        },"KalshiTraceExport").start()
    }
    override fun onSaveInstanceState(outState:Bundle){
        outState.putString("pendingTraceExport",pendingExportName)
        outState.putString("traceExportStatus",exportStatus)
        super.onSaveInstanceState(outState)
    }
    private fun dashboard(){
        if(!unlocked)return
        root.removeAllViews();root.gravity=Gravity.TOP
        val scroll=ScrollView(this).apply{isFillViewport=true}
        val content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(5),dp(8),dp(5),dp(20))}
        scroll.addView(content);root.addView(scroll)
        state=label("TRADING OFF",20f,muted).also{content.addView(it)}
        runtime=label("RUNTIME 00:00:00",14f,muted).also{content.addView(it)}
        balanceTitle=label("BALANCE",12f,muted).also{content.addView(it)}
        balance=label("—",39f).also{content.addView(it)}
        val row=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
        startButton=button("START"){startDirect()}
        stopButton=button("STOP"){
            startRequestId++
            authorizingStart=false
            // Never invalidate the session while a confirmed position is being reconciled.
            if(!KalshiPhoneTradingService.isWorkerRunning())KalshiPhoneApi(this).clearSession()
            command(KalshiPhoneTradingService.ACTION_STOP)
        }
        row.addView(startButton,LinearLayout.LayoutParams(0,dp(54),1f))
        row.addView(stopButton,LinearLayout.LayoutParams(0,dp(54),1f))
        content.addView(row)
        counts=label("WINS —     LOSSES —",18f).also{content.addView(it)}
        gainLabel=label("MONEY WON TODAY —",16f,green).also{content.addView(it)}
        lossLabel=label("MONEY LOST TODAY —",16f,red).also{content.addView(it)}
        content.addView(label("LOGS",17f))
        content.addView(button("COPY LOGS"){copyLogs()})
        exportStatusLabel=label(exportStatus,12f,muted).also{content.addView(it)}
        recoveryButton=button("REVIEW UNRESOLVED TRADE"){recoverSettledTrades()}.also{content.addView(it)}
        logs=label("—",11f,muted).apply{gravity=Gravity.START;setTextIsSelectable(true)}.also{content.addView(it)}
        if(Build.VERSION.SDK_INT>=33&&ContextCompat.checkSelfPermission(this,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        refresh()
        handler.removeCallbacks(refreshTimer);handler.postDelayed(refreshTimer,3000)
        handler.removeCallbacks(runtimeTimer);handler.post(runtimeTimer)
        if(!ledger.status().active)refreshKalshi(false)
    }
    private fun money(cents:Long):String="$"+BigDecimal(cents).movePointLeft(2).setScale(2,RoundingMode.UNNECESSARY).toPlainString()
    private fun refresh(){
        if(!unlocked||!::balance.isInitialized)return
        val s=ledger.status()
        val worker=KalshiPhoneTradingService.isWorkerRunning()
        val cutoff=ledger.dailyCutoffReason()
        val reason=when{
            authorizingStart->"AUTHORIZING / SELECTING BALANCE"
            s.locked->"SAFETY LOCK · ${s.reason}"
            !s.active&&worker->"STOPPING · RECONCILING"
            s.active&&cutoff!=null->"PAUSED · $cutoff · RESETS MIDNIGHT ET"
            s.active&&ledger.dailyStake()<KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS->"MONITORING ONLY · STAKE "+money(ledger.dailyStake())+" < "+money(KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS)
            s.active&&KalshiPhoneApi.inRateLimitCooldown()->"API COOLDOWN"
            s.active&&!worker->"WORKER NOT RUNNING"
            s.active&&s.reason!="TRADING_ACTIVE"->s.reason
            s.active&&System.currentTimeMillis()-s.updated>=90_000L->"BALANCE STALE · CHECK LOGS"
            s.active->""
            checkingBalance->"VERIFYING BALANCE"
            else->s.reason
        }
        val on=s.active&&worker&&!s.locked&&cutoff==null&&!KalshiPhoneApi.inRateLimitCooldown()&&ledger.dailyStake()>=KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS
        state.text=(if(on)"TRADING ON" else "TRADING OFF")+(if(reason.isBlank())"" else "\n$reason")
        state.setTextColor(if(on)green else if(s.locked)red else muted)
        val selected=ledger.liveBalance()
        balanceTitle.text=if(selected>0L)"TRADING BALANCE" else "ACCOUNT BALANCE"
        balance.text=if(selected>0L)money(selected) else s.equity?.let{money(it)}?:"—"
        startButton.isEnabled=!worker&&!s.active&&!s.locked&&!authorizingStart&&!checkingBalance&&!ledger.hasUnresolvedPattern()
        stopButton.isEnabled=true
        recoveryButton.visibility=if(!s.active&&!worker&&(ledger.recoveryTargets().isNotEmpty()||ledger.pendingFastReviews().isNotEmpty()))android.view.View.VISIBLE else android.view.View.GONE
        recoveryButton.isEnabled=!checkingBalance&&!authorizingStart
        val t=ledger.today()
        counts.text="WINS ${t.wins}       LOSSES ${t.losses}"
        gainLabel.text="MONEY WON TODAY  "+money(t.profit)
        lossLabel.text="MONEY LOST TODAY  "+money(t.loss)
        logs.text=ledger.recentEvents()
    }
    override fun onDestroy(){
        handler.removeCallbacks(refreshTimer)
        handler.removeCallbacks(runtimeTimer)
        if(authorizingStart){startRequestId++;if(!KalshiPhoneTradingService.isWorkerRunning())KalshiPhoneApi(this).clearSession()}
        super.onDestroy()
    }
}
