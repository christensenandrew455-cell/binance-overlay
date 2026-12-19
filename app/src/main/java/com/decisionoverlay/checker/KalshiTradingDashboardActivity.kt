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

/** Andrew's rule: stake below 1 contract (42c) = BALANCE TOO LOW on top,
 * never rounded up, never trading. Only while a session is active. */
internal fun isBalanceTooLow(active:Boolean, stakeCents:Long):Boolean =
    active && stakeCents<KalshiDeadZoneStrategy.MIN_BUDGET_CENTS

/** START/recovery entry gate. A review lock with nothing unresolved must
 * still reach the START unlock flow (ledger.unlockVerifiedFastReview
 * clears it after exchange verification + funding reconciliation);
 * gating only on FAST_ENTRY_REVIEW / pending targets stranded
 * DEADZONE_*_REVIEW and other review locks with START disabled forever.
 * Drawdown/anchor locks never enter here. A pending funding transfer
 * does not block entry: START reconciles it before any selection/trade. */
internal fun canStartOrRecover(active:Boolean,locked:Boolean,reason:String,
                               uncertain:Boolean,hasPendingReview:Boolean,
                               hasRecoveryTarget:Boolean):Boolean =
    !active && ((!locked&&!uncertain)||hasPendingReview||hasRecoveryTarget||
        (locked&&KalshiLedgerRules.unlockableReviewReason(reason)&&!uncertain))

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
    private var checkingBalance=false
    private var authorizingStart=false
    @Volatile private var startRequestId=0
    @Volatile private var stopGeneration=0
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
        // Arm the 7 PM ET daily summary and catch up a missed one
        // (once per ET day, deduped in the ledger).
        TradingNotifications.scheduleDailySummary(this)
        Thread({runCatching{TradingNotifications.maybeShowDailySummary(this,ledger)}},
            "KalshiDailySummaryCatchUp").start()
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
        handler.removeCallbacks(runtimeTimer)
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
        authenticate(
            onSuccess={unlocked=true;dashboard()},
            onUnavailable={locked("Enroll a strong fingerprint in Android Settings.")},
            onError={if(!unlocked)locked("Fingerprint required. Tap UNLOCK.")})
    }
    /** Fresh strong fingerprint. Required to open the dashboard AND again
     * for every START, so an already-unlocked screen left open cannot
     * start trading on password alone. */
    private fun authenticate(onSuccess:()->Unit,onUnavailable:()->Unit,onError:()->Unit){
        if(prompting||isFinishing||isDestroyed)return
        if(BiometricManager.from(this).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG)!=BiometricManager.BIOMETRIC_SUCCESS){
            onUnavailable();return
        }
        prompting=true
        BiometricPrompt(this,ContextCompat.getMainExecutor(this),
            object:BiometricPrompt.AuthenticationCallback(){
                override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult){
                    super.onAuthenticationSucceeded(result)
                    prompting=false
                    if(!isFinishing&&!isDestroyed)onSuccess()
                }
                override fun onAuthenticationError(code:Int,message:CharSequence){
                    super.onAuthenticationError(code,message)
                    prompting=false;onError()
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
    private fun canStartOrRecover():Boolean {
        val s=ledger.status()
        return canStartOrRecover(s.active,s.locked,s.reason,ledger.hasUncertainOrders(),
            ledger.pendingFastReviews().isNotEmpty(),ledger.recoveryTargets().isNotEmpty())
    }
    private fun startDirect(){
        if(!unlocked||isFinishing||authorizingStart||checkingBalance||KalshiPhoneTradingService.isWorkerRunning()||
            !canStartOrRecover())return
        // Fingerprint + password for every START, in that order.
        authenticate(
            onSuccess={if(unlocked&&!authorizingStart&&
                !KalshiPhoneTradingService.isWorkerRunning()&&canStartOrRecover())passwordDialog()},
            onUnavailable={Toast.makeText(this,"Enroll a strong fingerprint in Android Settings.",Toast.LENGTH_LONG).show()},
            onError={Toast.makeText(this,"Fingerprint required to start.",Toast.LENGTH_LONG).show()})
    }
    private fun passwordDialog(){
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
                        // STOP/cancel during authorization aborts before any
                        // further API call or ledger write.
                        check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                        // Only reconcile if an earlier attempt actually needs it, before any new session.
                        // Normal starts do not call the recovery endpoints.
                        for(ticker in ledger.pendingFastReviews()){
                            check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                            val review=api.reviewFastClaim(ticker)
                            when(review.getString("state")){
                                "NO_FILL"->ledger.confirmFastNoOrder(ticker)
                                "ORDER_EXISTS"->ledger.attachReviewedFastOrder(ticker,review.getString("orderId"),review.getString("side"))
                                else->error("HTTP_409_FAST_REVIEW_INCOMPLETE")
                            }
                        }
                        for(t in ledger.recoveryTargets()){
                            check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                            val recovered=api.recoverSettledEntry(t.ticker,t.orderId,t.side)
                            check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                            ledger.recordRecovered(t,recovered)
                            // Market finalized late (e.g. left open at STOP):
                            // its one net notification, labeled recovered.
                            // settledAt is the server settlement time.
                            TradingNotifications.showMarketNet(this,ledger,t.ticker,
                                recovered.settledAt,recovered=true)
                        }
                        // Funding left pending by STOP reconciles here,
                        // before balance/selection and before any trade:
                        // complete/failed clears the journal, unknown/
                        // pending blocks START (retry later; the transfer
                        // is never repeated). Worker/claim gates also
                        // refuse buys while funding is pending.
                        ledger.fundingPending()?.let{pending->
                            check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                            val status=api.patternFundingStatus(pending.clientId)
                            check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                            require(status.getString("clientId")==pending.clientId)
                            when(val state=status.getString("state")){
                                "complete","failed"->{
                                    require(status.getInt("source")==pending.source&&
                                        status.getInt("destination")==pending.destination&&
                                        status.getLong("amountCents")==pending.amountCents)
                                    ledger.clearFundingPending(pending,state)
                                    ledger.log("FUNDING_RECONCILED_AT_START",
                                        "clientId=${pending.clientId} state=$state amountCents=${pending.amountCents}")
                                }
                                else->error("HTTP_409_FUNDING_PENDING_RECONCILE")
                            }
                        }
                        check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                        val funds=api.balance()
                        check(request==startRequestId){"TRADING_SESSION_CLEARED"}
                        ledger.connectionVerified(funds)
                        ledger.unlockVerifiedFastReview()
                        if(ledger.hasUncertainOrders()||ledger.status().locked||ledger.fundingPending()!=null){
                            // Plain reason + auto-clear path in the log:
                            // review locks clear here once recovery proves
                            // nothing unresolved; drawdown locks re-check
                            // against equity at START and never clear here.
                            ledger.log("START_LOCK_REMAINS",
                                "reason=${ledger.status().reason} uncertain=${ledger.hasUncertainOrders()} fundingPending=${ledger.fundingPending()!=null}; press START again after settlement/recovery completes")
                            error("HTTP_409_SAFETY_LOCK_REMAINS")
                        }
                        funds
                    }
                    runOnUiThread{
                        if(request!=startRequestId||isFinishing||isDestroyed||!unlocked){
                            if(!KalshiPhoneTradingService.isWorkerRunning())api.clearSession()
                            return@runOnUiThread
                        }
                        if(attempt.isSuccess)chooseBudget(attempt.getOrThrow(),request)
                        else{
                            val safe=KalshiApiErrors.safeCode(attempt.exceptionOrNull()?.message)
                            ledger.log("START_AUTH_FAILED",safe)
                            cancelStart()
                            Toast.makeText(this,"Start blocked: $safe",Toast.LENGTH_LONG).show()
                        }
                    }
                },"KalshiStartAuthorization").start()
            }.show()
    }
    private fun chooseBudget(funds:KalshiPhoneApi.Funds,request:Int){
        val maximum=minOf(funds.cashCents,funds.equityCents)
        if(maximum<=0L){ledger.log("START_REJECTED","NO_AVAILABLE_FUNDS");cancelStart();return}
        fun startWith(cents:Long,percent:Int,serverOnly:Boolean){
            if(request!=startRequestId||!authorizingStart||isFinishing||isDestroyed)return
            val saved=runCatching{require(cents in 1L..maximum);ledger.saveLiveSettings(cents,percent,serverOnly)}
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
        fun chooseMode(cents:Long,percent:Int){
            // Manual switch: Regular = phone watches for hit-20, server
            // turns on at 35 (cheap usage). Server Only = server stream
            // armed all market, detects hit-20 itself (more Vercel usage).
            val labels=arrayOf(
                "Regular — phone watch + server at 35 (less server usage)",
                "Server Only — just server watches everything (more server usage)")
            var chosenMode=if(ledger.serverOnly())1 else 0
            AlertDialog.Builder(this).setTitle("Watch mode")
                .setSingleChoiceItems(labels,chosenMode){_,which->chosenMode=which}
                .setNegativeButton("Cancel"){_,_->cancelStart()}
                .setOnCancelListener{cancelStart()}
                .setPositiveButton("Start"){_,_->startWith(cents,percent,chosenMode==1)}
                .show()
        }
        fun launchBudget(cents:Long){
            // Every START asks percent, full or custom; 2% pre-selected.
            val labels=KalshiDeadZoneStrategy.PERCENTS.map{"$it% of balance per trade"}.toTypedArray()
            var chosen=KalshiDeadZoneStrategy.PERCENTS.indexOf(KalshiDeadZoneStrategy.DEFAULT_PERCENT)
            AlertDialog.Builder(this).setTitle("Percent of balance per trade")
                .setSingleChoiceItems(labels,chosen){_,which->chosen=which}
                .setNegativeButton("Cancel"){_,_->cancelStart()}
                .setOnCancelListener{cancelStart()}
                .setPositiveButton("Next"){_,_->chooseMode(cents,KalshiDeadZoneStrategy.PERCENTS[chosen])}
                .show()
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
    private fun refreshKalshi(showToast:Boolean=true) {
        if(!unlocked || checkingBalance || authorizingStart) return
        // Balance is authenticated: before START (or after STOP/expiry)
        // there is no session, so do not call it — show last known equity
        // labelled as such instead of failing/overwriting the status.
        if(!KalshiPhoneApi(this).hasSession()){refresh();return}
        checkingBalance=true
        val generation=stopGeneration
        refresh()
        Thread {
            val result=runCatching {
                val network=KalshiPhoneApi(this)
                val funds=network.balance()
                // A refresh landing after STOP must not overwrite the
                // user's stop status with CONNECTED/failed.
                if(generation==stopGeneration)ledger.connectionVerified(funds)
            }
            if(result.isFailure&&generation==stopGeneration) {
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

    private fun balanceTooLow():Boolean=isBalanceTooLow(ledger.status().active,ledger.dailyStake())
    private fun copyLogs(){
        val summary="Kalshi Trader\nStatus: "+(if(balanceTooLow())"BALANCE TOO LOW" else ledger.status().reason)+"\n"+runtime.text+"\nTrading balance: "+money(ledger.liveBalance())+"\n\n"+ledger.recentEvents(true).take(180_000)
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
            stopGeneration++
            authorizingStart=false
            // STOP is complete and immediate: discard session + reset
            // selection now, even with a position left open (record kept).
            KalshiPhoneApi(this).clearSession();ledger.resetSessionSelectionIfFlat()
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
        val worker=KalshiPhoneTradingService.isWorkerRunning()
        if(!worker&&ledger.status().active){
            // Worker vanished while ledger says active: complete-stop
            // semantics, session and selection forgotten.
            ledger.stop("TRADING_PROCESS_INTERRUPTED")
            KalshiPhoneApi(this).clearSession()
            ledger.resetSessionSelectionIfFlat()
        }
        val s=ledger.status()
        val balanceTooLow=isBalanceTooLow(s.active,ledger.dailyStake())
        val cutoff=ledger.dailyCutoffReason()
        val reason=when{
            authorizingStart->"AUTHORIZING / SELECTING BALANCE"
            s.locked->"SAFETY LOCK · ${s.reason}"
            !s.active&&worker->"STOPPING"
            balanceTooLow->"STAKE TOO SMALL · "+money(ledger.dailyStake())+" < "+money(KalshiDeadZoneStrategy.MIN_BUDGET_CENTS)+" MIN · RAISE % OR AMOUNT · NOT TRADING"
            s.active&&cutoff!=null->"PAUSED · $cutoff · RESETS MIDNIGHT ET"
            s.active&&KalshiPhoneApi.inRateLimitCooldown()->"API COOLDOWN"
            s.active&&!worker->"WORKER NOT RUNNING"
            s.active&&s.reason!="TRADING_ACTIVE"->s.reason
            s.active&&System.currentTimeMillis()-s.updated>=90_000L->"BALANCE STALE · CHECK LOGS"
            s.active->""
            checkingBalance->"VERIFYING BALANCE"
            else->s.reason
        }
        val on=s.active&&worker&&!s.locked&&cutoff==null&&!KalshiPhoneApi.inRateLimitCooldown()&&!balanceTooLow
        state.text=(if(balanceTooLow)"BALANCE TOO LOW" else if(on)"TRADING ON" else "TRADING OFF")+(if(reason.isBlank())"" else "\n$reason")
        state.setTextColor(if(on)green else if(s.locked||balanceTooLow)red else muted)
        val selected=ledger.liveBalance()
        balanceTitle.text=when{
            selected>0L->"TRADING BALANCE"
            KalshiPhoneApi(this).hasSession()->"ACCOUNT BALANCE"
            s.equity!=null->"ACCOUNT BALANCE (LAST KNOWN · START TO REFRESH)"
            else->"ACCOUNT BALANCE (START TO LOAD)"
        }
        balance.text=if(selected>0L)money(selected) else s.equity?.let{money(it)}?:"—"
        startButton.isEnabled=!worker&&!authorizingStart&&!checkingBalance&&canStartOrRecover()
        stopButton.isEnabled=true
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
