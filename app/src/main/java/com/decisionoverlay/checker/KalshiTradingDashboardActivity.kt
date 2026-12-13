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
    private lateinit var wager:TextView
    private lateinit var liveSettingsButton:Button
    private lateinit var liveSettingsLabel:TextView
    private lateinit var runtime:TextView
    private lateinit var marketCount:TextView
    private lateinit var activePositions:LinearLayout
    private lateinit var recoveryButton:Button
    private lateinit var balanceAge:TextView
    private lateinit var counts:TextView
    private lateinit var logs:TextView
    private lateinit var gainLabel:TextView
    private lateinit var lossLabel:TextView
    private lateinit var gainBar:ProgressBar
    private lateinit var lossBar:ProgressBar
    private lateinit var startButton:Button
    private lateinit var stopButton:Button
    private var checkingBalance=false
    private var authorizingStart=false
    private var startRequestId=0
    private val ledger by lazy {KalshiPhoneLedger(this)}
    private val permission=registerForActivityResult(
        ActivityResultContracts.RequestPermission()) {}
    private var mergeBusy=false
    private val selectedMergeFiles=linkedSetOf<android.net.Uri>()
    private var mergeSelectionLabel:TextView?=null
    private val mergeFilesPicker=registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){uris->
        selectedMergeFiles.addAll(uris)
        refreshMergeSelection()
    }
    private val mergeFolderPicker=registerForActivityResult(ActivityResultContracts.OpenDocumentTree()){uri->
        if(uri!=null){
            val found=runCatching{
                val parent=android.provider.DocumentsContract.getTreeDocumentId(uri)
                val children=android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(uri,parent)
                val projection=arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val result=ArrayList<android.net.Uri>()
                contentResolver.query(children,projection,null,null,null)?.use{cursor->
                    while(cursor.moveToNext()){
                        val name=cursor.getString(1).orEmpty()
                        if(name.startsWith("Kalshi-BRTI-1s-",ignoreCase=true)&&name.endsWith(".csv",ignoreCase=true))
                            result.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(uri,cursor.getString(0)))
                    }
                } ?: error("Cannot read folder")
                result
            }
            found.onSuccess{selectedMergeFiles.addAll(it);refreshMergeSelection()
                if(it.isEmpty())Toast.makeText(this,"No BRTI daily CSVs found in this folder",Toast.LENGTH_LONG).show()
            }.onFailure{Toast.makeText(this,"Cannot read folder: "+it.message,Toast.LENGTH_LONG).show()}
        }
    }
    private val refreshTimer=object:Runnable {
        override fun run() {
            if(unlocked){
                refresh()
                handler.postDelayed(this,3000)
            }
        }
    }

    private val runtimeTimer=object:Runnable {
        override fun run(){
            if(unlocked && ::runtime.isInitialized){
                refreshRuntime()
                handler.postDelayed(this,1000)
            }
        }
    }
    private fun refreshRuntime(){
        val ms=KalshiPhoneTradingService.runtimeMillis()
        runtime.text=if(ms==null) "RUNTIME —" else {
            val seconds=ms/1000
            "RUNTIME "+String.format(java.util.Locale.US,"%02d:%02d:%02d",seconds/3600,(seconds/60)%60,seconds%60)
        }
    }

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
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
    /** Ask for the Vercel `PASSWORD` on every Start, never persist it on the phone. */
    private fun editLiveSettings(startAfterSave:Boolean=false){
        if(ledger.status().active||KalshiPhoneTradingService.isWorkerRunning()||authorizingStart)return
        val layout=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(8),dp(20),0)}
        val balanceInput=EditText(this).apply{
            inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            hint="Trading balance ($)"
            if(ledger.liveBalance()>0)setText(BigDecimal(ledger.liveBalance()).movePointLeft(2).toPlainString())
        }
        layout.addView(label("Session balance ($)",14f));layout.addView(balanceInput)
        AlertDialog.Builder(this).setTitle("Session budget").setMessage("Each trade uses 30% of the opening UTC-day trading balance, capped by remaining funds. BTC opposite-side strategy; 90¢ take profit, 10¢ stop. Pause new entries at +5% realized daily profit, then resume next UTC day. Losses can exceed the stop if liquidity is unavailable.")
            .setView(layout).setNegativeButton("Cancel",null)
            .setPositiveButton("Save"){_,_->
                val result=runCatching{
                    val cents=balanceInput.text.toString().toBigDecimal().movePointRight(2).longValueExact()
                    ledger.saveLiveSettings(cents)
                }
                if(result.isFailure)Toast.makeText(this,"Enter a positive dollar amount while stopped.",Toast.LENGTH_LONG).show()
                else if(startAfterSave)authorizeLiveStart()
                refresh()
            }.show()
    }
    private fun startDirect() {
        if(!unlocked || isFinishing || authorizingStart || checkingBalance || KalshiPhoneTradingService.isWorkerRunning() ||
            ledger.status().active || ledger.status().locked || KalshiOvernightBacktestService.running()) return
        editLiveSettings(startAfterSave=true)
    }
    private fun authorizeLiveStart(){
        if(ledger.liveBalance()<=0L)return
        val field=EditText(this).apply {
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint="Trading password"
            isSingleLine=true
        }
        AlertDialog.Builder(this)
            .setTitle("Start Kalshi trading")
            .setMessage("Enter the password you set in Vercel.")
            .setView(field)
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Start") { _,_ ->
                val password=field.text.toString()
                field.text.clear()
                if(password.isEmpty()) {
                    Toast.makeText(this,"Enter your trading password",Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                authorizingStart=true
                val request=++startRequestId
                refresh()
                Thread({
                    val attempt=runCatching {KalshiPhoneApi(this).authorizeStart(password)}
                    runOnUiThread {
                        if(request!=startRequestId || !unlocked || isFinishing) {
                            KalshiPhoneApi(this).clearSession()
                            return@runOnUiThread
                        }
                        authorizingStart=false
                        if(attempt.isSuccess) {
                            command(KalshiPhoneTradingService.ACTION_START)
                        } else {
                            val error=attempt.exceptionOrNull()?.message.orEmpty()
                            val safe=error.takeIf{Regex("^HTTP_[0-9]{3}_[A-Z0-9_]{1,120}$").matches(it)} ?: attempt.exceptionOrNull()?.javaClass?.simpleName.orEmpty()
                            ledger.log("START_AUTH_FAILED",safe)
                            val display=when {
                                "PASSWORD_INCORRECT" in error -> "Incorrect password"
                                "PASSWORD_NOT_CONFIGURED" in error -> "Set the Vercel variable: PASSWORD"
                                "HTTP_404" in error -> "New server code not deployed yet"
                                else -> "Trading authorization failed. Check your connection."
                            }
                            Toast.makeText(this,display,Toast.LENGTH_LONG).show()
                        }
                        refresh()
                    }
                },"KalshiStartAuthorization").start()
            }.show()
    }

    /** Read-only repair of a confirmed settled buy. Never starts or unlocks the trader. */
    private fun recoverSettledTrades(){
        if(!unlocked||isFinishing||checkingBalance||authorizingStart||ledger.status().active||KalshiPhoneTradingService.isWorkerRunning())return
        val targets=ledger.recoveryTargets()
        if(targets.isEmpty()){
            Toast.makeText(this,"No confirmed entry awaiting settlement recovery",Toast.LENGTH_LONG).show()
            return
        }
        val field=EditText(this).apply{
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint="Trading password";isSingleLine=true
        }
        AlertDialog.Builder(this).setTitle("Recover settled trades")
            .setMessage("Read actual fills and settlement from Kalshi. No orders will be placed. The safety lock stays in place.")
            .setView(field).setNegativeButton("Cancel",null).setPositiveButton("Recover"){_,_->
                val password=field.text.toString();field.text.clear()
                if(password.isBlank()||ledger.status().active||KalshiPhoneTradingService.isWorkerRunning())return@setPositiveButton
                authorizingStart=true;refresh()
                Thread{
                    val api=KalshiPhoneApi(this)
                    val result=runCatching{
                        api.authorizeStart(password)
                        var n=0
                        for(t in targets){
                            val recovered=api.recoverSettledEntry(t.ticker,t.orderId,t.side)
                            ledger.recordRecovered(t,recovered)
                            n++
                        }
                        ledger.updateFunds(api.balance())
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
                            Toast.makeText(this,if(result.isSuccess)"Recovered ${result.getOrThrow()} trade(s); lock retained"
                                else "Recovery pending: $detail",Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }.show()
    }
    private fun inTradingWindow():Boolean {
        return true // New pattern worker watches 24 hours; entry rules enforce their own windows.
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

    private fun copyLogs() {
        val summary="Kalshi Trader\nStatus: " + (if (ledger.status().active && KalshiPhoneApi.inRateLimitCooldown()) "API_COOLDOWN" else if (ledger.status().active && !inTradingWindow()) "WAITING_FOR_WINDOW" else ledger.status().reason) +
            "\n\nRecent logs:\n" + ledger.recentEvents()
        val clipboard=getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Kalshi Trader logs",summary))
        Toast.makeText(this,"Logs copied",Toast.LENGTH_SHORT).show()
    }

    private fun downloadLiveTrace(){
        val source=KalshiLivePriceTrace.latest(ledger.traceDirectory)
        if(source==null){Toast.makeText(this,"No live price trace yet",Toast.LENGTH_SHORT).show();return}
        Thread({
            val saved=runCatching{
                val filename=source.name
                if(Build.VERSION.SDK_INT>=29){
                    val values=android.content.ContentValues().apply{
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,filename)
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"text/csv")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS)
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
                    }
                    val uri=contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values)
                        ?:error("TRACE_DOWNLOAD_FAILED")
                    try{
                        (contentResolver.openOutputStream(uri)?:error("TRACE_DOWNLOAD_FAILED")).use{KalshiLivePriceTrace.copySnapshot(source,it)}
                        contentResolver.update(uri,android.content.ContentValues().apply{put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)},null,null)
                    }catch(e:Exception){contentResolver.delete(uri,null,null);throw e}
                    "Downloads/"+filename
                }else{
                    val dir=getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)?:filesDir
                    java.io.File(dir,filename).outputStream().use{KalshiLivePriceTrace.copySnapshot(source,it)}
                    java.io.File(dir,filename).absolutePath
                }
            }
            runOnUiThread{Toast.makeText(this,saved.fold({"Saved: "+it},{"Trace download failed: "+it.javaClass.simpleName}),Toast.LENGTH_LONG).show()}
        },"KalshiTraceExport").start()
    }
    private fun saveBacktestReport(results:Boolean=false,recent:Boolean=false,flow:Boolean=false,ticks:Boolean=false){
        val source=(if(ticks)KalshiOvernightBacktestService.tickFile(this) else if(results)KalshiOvernightBacktestService.resultsFile(this) else KalshiOvernightBacktestService.exportFile(this,recent,flow))?:return
        val filename=(if(ticks){if(source.name.startsWith("kalshi-ticks-fast-"))"Kalshi-nine-coin-price-sample-" else "Kalshi-nine-coin-ticks-"} else if(results)"Kalshi-100-day-results-" else if(flow)"Kalshi-four-coin-volume-10-day-" else if(recent)"Kalshi-180-minute-raw-" else "Kalshi-ETH-SOL-XRP-100-day-raw-")+java.time.LocalDate.now(ZoneId.of("America/New_York"))+"-"+System.currentTimeMillis()+".csv"
        Thread({
        val saved=runCatching{
            if(Build.VERSION.SDK_INT>=29){
                val values=android.content.ContentValues().apply{
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,filename)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"text/csv")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS)
                    put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
                }
                val uri=contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values)
                    ?:error("Cannot create download")
                try{
                    val output=contentResolver.openOutputStream(uri)?:error("Cannot open download")
                    output.use{dest->if(ticks)KalshiTickHistory.copySnapshot(source,dest) else source.inputStream().use{it.copyTo(dest)}}
                    val done=android.content.ContentValues().apply{put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)}
                    contentResolver.update(uri,done,null,null)
                }catch(e:Exception){contentResolver.delete(uri,null,null);throw e}
                "Downloads/"+filename
            }else{
                val dir=getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)?:filesDir
                val file=java.io.File(dir,filename)
                if(ticks)file.outputStream().use{KalshiTickHistory.copySnapshot(source,it)} else source.copyTo(file,overwrite=true)
                file.absolutePath
            }
        }
        runOnUiThread{Toast.makeText(this,saved.fold({"Saved: "+it},{"Download failed: "+it.javaClass.simpleName}),Toast.LENGTH_LONG).show()}
        },"KalshiBacktestDownload").start()
    }

    private fun refreshMergeSelection(){
        mergeSelectionLabel?.text="${selectedMergeFiles.size} CSV files selected"
    }

    private fun showMergeFiles(){
        if(mergeBusy){Toast.makeText(this,"A CSV merge is already running",Toast.LENGTH_SHORT).show();return}
        val panel=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(12),dp(8),dp(12),dp(12))}
        panel.addView(label("Add your existing BRTI CSV files or their folder. Files are sorted by UTC timestamps, with no app-imposed count or size limit. No network download is needed.",16f))
        mergeSelectionLabel=label("",14f).also{panel.addView(it)}
        refreshMergeSelection()
        panel.addView(button("ADD FILES"){mergeFilesPicker.launch(arrayOf("*/*"))})
        panel.addView(button("ADD FOLDER"){mergeFolderPicker.launch(null)})
        panel.addView(button("CLEAR SELECTION"){selectedMergeFiles.clear();refreshMergeSelection()})
        val dialog=AlertDialog.Builder(this).setTitle("MERGE BTC CSV FILES").setView(panel).setNegativeButton("CLOSE",null).create()
        panel.addView(button("MERGE"){
            if(selectedMergeFiles.isEmpty()){
                Toast.makeText(this,"Add CSV files first",Toast.LENGTH_SHORT).show()
            }else{
                val sources=selectedMergeFiles.map{uri->
                    BrtiCsvMerge.Source(uri.lastPathSegment?:"CSV"){
                        contentResolver.openInputStream(uri)?:error("Cannot open selected CSV")
                    }
                }
                dialog.dismiss()
                saveCombinedBrti(sources)
            }
        })
        dialog.setOnDismissListener{mergeSelectionLabel=null}
        dialog.show()
    }

    private fun saveCombinedBrti(sources:List<BrtiCsvMerge.Source>){
        if(mergeBusy)return
        mergeBusy=true
        val progress=label("Preparing CSV merge…",14f)
        val dialog=AlertDialog.Builder(this).setTitle("MERGING BTC CSV FILES").setView(progress).setCancelable(false).create()
        dialog.show()
        val filename="Kalshi-BRTI-Combined-"+System.currentTimeMillis()+".csv"
        Thread({
            val result=runCatching{
                val update:(String)->Unit={message->runOnUiThread{if(!isDestroyed)progress.text=message}}
                val scratch=java.io.File(cacheDir,"brti-csv-merge")
                if(Build.VERSION.SDK_INT>=29){
                    val values=android.content.ContentValues().apply{
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,filename)
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"text/csv")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS)
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
                    }
                    val uri=contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values)
                        ?:error("Cannot create combined CSV")
                    try{
                        val summary=(contentResolver.openOutputStream(uri)?:error("Cannot open output")).use{
                            BrtiCsvMerge.merge(sources,scratch,it,update)
                        }
                        check(contentResolver.update(uri,android.content.ContentValues().apply{
                            put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)
                        },null,null)>0){"Cannot publish combined CSV"}
                        "Downloads/"+filename to summary
                    }catch(e:Exception){contentResolver.delete(uri,null,null);throw e}
                }else{
                    val dir=getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)?:filesDir
                    val file=java.io.File(dir,filename)
                    try{
                        val summary=file.outputStream().use{BrtiCsvMerge.merge(sources,scratch,it,update)}
                        file.absolutePath to summary
                    }catch(e:Exception){file.delete();throw e}
                }
            }
            runOnUiThread{
                mergeBusy=false
                if(!isFinishing&&!isDestroyed){
                    dialog.dismiss()
                    val message=result.fold({(path,stats)->
                        "Saved: $path\n${java.time.Instant.ofEpochSecond(stats.first)} to ${java.time.Instant.ofEpochSecond(stats.last)}\n${stats.rows} unique seconds, ${stats.missing} marked missing, ${stats.gaps} absent seconds. Original files unchanged."
                    },{"Merge failed: "+(it.message?:it.javaClass.simpleName)+". Original files unchanged."})
                    AlertDialog.Builder(this).setTitle("CSV MERGE").setMessage(message).setPositiveButton("OK",null).show()
                }
            }
        },"BrtiCombinedCsvExport").start()
    }

    private fun downloadSecondFiles(){
        if(KalshiOvernightBacktestService.runningTicks()){
            Toast.makeText(this,"Finish or stop the backtest first",Toast.LENGTH_SHORT).show();return
        }
        val source=KalshiOvernightBacktestService.brtiFile(this)
        if(source==null){Toast.makeText(this,"Run Backtest to prepare the single CSV",Toast.LENGTH_SHORT).show();return}
        if(mergeBusy)return
        mergeBusy=true
        Thread({
            val saved=runCatching{
                val filename=source.name
                if(Build.VERSION.SDK_INT>=29){
                    val values=android.content.ContentValues().apply{
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,filename)
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"text/csv")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS)
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
                    }
                    val uri=contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values)
                        ?:error("Cannot create download")
                    try{
                        (contentResolver.openOutputStream(uri)?:error("Cannot open download")).use{out->
                            source.inputStream().use{it.copyTo(out,256*1024)}
                        }
                        check(contentResolver.update(uri,android.content.ContentValues().apply{
                            put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)
                        },null,null)>0){"Cannot publish download"}
                    }catch(e:Exception){contentResolver.delete(uri,null,null);throw e}
                    "Downloads/"+filename
                }else{
                    val dir=getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)?:filesDir
                    source.copyTo(java.io.File(dir,filename),overwrite=true).absolutePath
                }
            }
            runOnUiThread{
                mergeBusy=false
                Toast.makeText(this,saved.fold({"Saved: "+it},{"Download failed: "+it.message}),Toast.LENGTH_LONG).show()
            }
        },"BrtiSingleCsvDownload").start()
    }
    private fun startTickBacktest(){
        if(mergeBusy){Toast.makeText(this,"Wait for the current file operation to finish",Toast.LENGTH_SHORT).show();return}
        val service=KalshiOvernightBacktestService.Companion
        if(service.runningTicks()){showTickBacktest();return}
        if(!unlocked||ledger.status().active||KalshiPhoneTradingService.isWorkerRunning()||service.running()||authorizingStart){
            Toast.makeText(this,"Stop live trading and other backtests first.",Toast.LENGTH_LONG).show()
            return
        }
        authorizeIndexBacktest()
    }
    private fun showTickBacktest(){
        val service=KalshiOvernightBacktestService.Companion
        val panel=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(12),dp(8),dp(12),dp(12))}
        panel.addView(label("Exact Kalshi CF Benchmarks Bitcoin index (BRTI), 100 complete UTC days, all 24 hours per day. 8,640,000 expected seconds. Missing observations are marked, not estimated.\n"+service.brtiRangeLabel(this),16f))
        val report=label(service.tickProgress(this),12f)
        report.setTextIsSelectable(true)
        panel.addView(ScrollView(this).apply{addView(report)},LinearLayout.LayoutParams(-1,dp(220)))
        val stop=button("STOP BACKTEST"){if(service.runningTicks())service.cancel()}
        panel.addView(stop)
        val download=button("DOWNLOAD"){downloadSecondFiles()}
        panel.addView(download)
        panel.addView(button("MERGE EXISTING FILES"){showMergeFiles()})
        val dialog=AlertDialog.Builder(this).setTitle("BTC 100-DAY SECOND BACKTEST").setView(panel).create()
        val poll=object:Runnable{
            override fun run(){
                if(!dialog.isShowing||isFinishing||isDestroyed)return
                report.text=service.tickProgress(this@KalshiTradingDashboardActivity)
                stop.isEnabled=service.runningTicks()
                download.isEnabled=!service.runningTicks()&&!mergeBusy&&service.brtiFile(this@KalshiTradingDashboardActivity)!=null
                handler.postDelayed(this,500)
            }
        }
        dialog.setOnDismissListener{handler.removeCallbacks(poll)}
        dialog.show();handler.post(poll)
    }
    private fun authorizeIndexBacktest(){
        val field=android.widget.EditText(this).apply{
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint="Vercel password";isSingleLine=true
        }
        AlertDialog.Builder(this).setTitle("Read-only index history")
            .setMessage("Download BRTI for the most recent 100 complete UTC days (8,640,000 seconds, 2,400 hours). Data is written directly to one CSV as each hour finishes. Previously saved data is reused. Missing seconds are marked, not estimated. Your protected read-only session is required. No orders can be placed.")
            .setView(field).setNegativeButton("CANCEL",null).setPositiveButton("RUN"){_,_->
                val password=field.text.toString();field.text.clear()
                if(password.isBlank()||authorizingStart)return@setPositiveButton
                authorizingStart=true
                Thread({
                    val attempt=runCatching{KalshiIndexVolumeHistory.authorize(password)}
                    runOnUiThread{
                        authorizingStart=false
                        if(attempt.isSuccess&&unlocked&&!isFinishing&&!ledger.status().active&&!KalshiPhoneTradingService.isWorkerRunning()&&!KalshiOvernightBacktestService.running()){
                            val closes=KalshiIndexVolumeHistory.btcSecondRange()
                            try{
                                KalshiOvernightBacktestService.launch(this,KalshiIndexVolumeHistory.BTC_SECOND_SELECTOR,closes.first,closes.last,false)
                                showTickBacktest()
                                refresh()
                            }catch(e:Exception){
                                KalshiIndexVolumeHistory.clear()
                                Toast.makeText(this,"Could not launch index study",Toast.LENGTH_LONG).show()
                            }
                        }else{
                            KalshiIndexVolumeHistory.clear()
                            Toast.makeText(this,attempt.exceptionOrNull()?.message?:"Index study not started",Toast.LENGTH_LONG).show()
                        }
                    }
                },"KalshiIndexAuthorization").start()
            }.show()
    }
    private fun backtestPreview(report:String):String = report
    private fun showOvernightBacktest(newExport:Boolean=false,recent:Boolean=false,flow:Boolean=false){
        val service=KalshiOvernightBacktestService.Companion
        val title=if(flow)KalshiIndexVolumeHistory.TITLE else if(recent)KalshiRecentBacktest.TITLE else MultiCoinRawHistory.TITLE
        if(service.running()&&(service.runningRecent()!=recent||service.runningFlow()!=flow)){showOvernightBacktest(recent=service.runningRecent(),flow=service.runningFlow());return}
        val existing=if(service.running())null else service.result(this,recent,flow)?.takeIf{it.startsWith(title)}
        val starting=!service.running() && (existing==null || newExport)
        if(starting){
            if(ledger.status().active || KalshiPhoneTradingService.isWorkerRunning() || authorizingStart){
                Toast.makeText(this,"Stop the live trader and allow its worker to finish shutting down before running historical requests.",Toast.LENGTH_LONG).show()
                return
            }
            if(!unlocked || authorizingStart || service.running())return
            if(flow){authorizeIndexBacktest();return}
            val closes=if(recent)KalshiRecentBacktest.closes(java.time.Instant.now()) else MultiCoinRawHistory.closes(java.time.Instant.now())
            try {
                service.launch(this,if(recent)KalshiRecentBacktest.SELECTOR else MultiCoinRawHistory.SELECTOR,closes.first,closes.last,research=false)
                showOvernightBacktest(recent=recent,flow=flow)
                refresh()
            } catch(e:Exception){
                Toast.makeText(this,"Could not start historical backtest: "+(e.message?:"unknown error"),Toast.LENGTH_LONG).show()
            }
            return
        }
        val panel=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            setPadding(dp(12),dp(8),dp(12),dp(12))
        }
        panel.addView(label(if(flow)"BTC, ETH, SOL, XRP • 10 days • index and directional volume" else if(recent)"BTC, ETH, SOL, XRP • latest 12 completed 15-minute intervals" else "ETH, SOL, XRP • 100 full UTC days each • raw Kalshi data",16f))
        val report=label(existing?.let{backtestPreview(it)}?:"Preparing historical data…",12f)
        report.setTextIsSelectable(true)
        val scroll=ScrollView(this).apply{addView(report)}
        panel.addView(scroll,LinearLayout.LayoutParams(-1,dp(300)))
        var resultText=existing
        val download=button("DOWNLOAD"){if(resultText!=null)saveBacktestReport(recent=recent,flow=flow)}
        download.isEnabled=existing!=null
        panel.addView(download)
        panel.addView(button("STOP BACKTEST"){service.cancel()})
        val downloadResults=button("DOWNLOAD RESULTS"){if(resultText!=null)saveBacktestReport(results=true)}
        downloadResults.visibility=if(!flow&&!recent&&existing!=null&&service.resultsFile(this)!=null)android.view.View.VISIBLE else android.view.View.GONE
        panel.addView(downloadResults)
        val dialog=AlertDialog.Builder(this).setTitle("BACKTEST")
            .setView(panel).create()
        if(existing!=null){
            panel.addView(button(if(recent)"RUN LATEST 180 MINUTES" else "NEW EXPORT"){dialog.dismiss();showOvernightBacktest(newExport=true,recent=recent,flow=flow)})
        }
        val retryButton=button("RETRY BACKTEST"){dialog.dismiss();showOvernightBacktest(newExport=true,recent=recent,flow=flow)}
        retryButton.visibility=android.view.View.GONE
        panel.addView(retryButton)
        val poll=object:Runnable{
            override fun run(){
                if(!dialog.isShowing || isFinishing || isDestroyed)return
                if(!service.running()){
                    val saved=service.result(this@KalshiTradingDashboardActivity,recent,flow)
                    if(saved!=null && saved.startsWith(title) && service.progress(this@KalshiTradingDashboardActivity).startsWith("CSV saved")){
                        resultText=saved;report.text=backtestPreview(saved);download.isEnabled=true
                        downloadResults.visibility=if(!flow&&!recent&&service.resultsFile(this@KalshiTradingDashboardActivity)!=null)android.view.View.VISIBLE else android.view.View.GONE
                        scroll.scrollTo(0,0)
                        return
                    }
                }
                report.text=service.progress(this@KalshiTradingDashboardActivity)
                if(service.running())handler.postDelayed(this,1500)
                else retryButton.visibility=android.view.View.VISIBLE
            }
        }
        dialog.setOnDismissListener{handler.removeCallbacks(poll)}
        dialog.show()
        if(starting||service.running()||existing==null)handler.postDelayed(poll,1000)
    }

    private fun dashboard(){
        if(!unlocked)return
        root.removeAllViews();root.gravity=Gravity.TOP
        val scroll=ScrollView(this).apply {isFillViewport=true}
        val content=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(5),dp(8),dp(5),dp(20))
        }
        scroll.addView(content);root.addView(scroll)
        content.addView(label("KALSHI TRADER",24f))
        state=label("CHECKING SECURE CONNECTION",13f,muted).also{content.addView(it)}
        runtime=label("RUNTIME —",13f,muted).also{content.addView(it)}
        content.addView(label("ACCOUNT BALANCE",12f,muted))
        balance=label("—",39f).also{content.addView(it)}
        balanceAge=label("BALANCE NOT YET VERIFIED",11f,muted).also{content.addView(it)}
        wager=label("MAX TRADE AMOUNT —",14f,muted).also{content.addView(it)}
        liveSettingsLabel=label("TRADING BALANCE —",14f,muted).also{content.addView(it)}
        liveSettingsButton=button("SET SESSION BALANCE"){editLiveSettings()}.also{content.addView(it)}
        val row=LinearLayout(this).apply {orientation=LinearLayout.HORIZONTAL}
        startButton=button("START") { startDirect() }
        stopButton=button("STOP") {
            startRequestId++
            authorizingStart=false
            KalshiPhoneApi(this).clearSession()
            command(KalshiPhoneTradingService.ACTION_STOP)
        }
        row.addView(startButton,LinearLayout.LayoutParams(0,dp(54),1f))
        row.addView(stopButton,LinearLayout.LayoutParams(0,dp(54),1f))
        content.addView(row)
        content.addView(button("REFRESH") { refreshKalshi() })
        recoveryButton=button("REVIEW UNRESOLVED TRADE") { recoverSettledTrades() }.also{
            it.visibility=android.view.View.GONE;content.addView(it)
        }
        content.addView(button("BACKTEST") { startTickBacktest() })
        content.addView(button("MERGE FILES") { showMergeFiles() })
        counts=label("WINS —    LOSSES —",18f).also{content.addView(it)}
        gainLabel=label("MONEY MADE —",13f,green).also{content.addView(it)}
        gainBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {
            max=100;progressTintList=android.content.res.ColorStateList.valueOf(green)
        }
        content.addView(gainBar,LinearLayout.LayoutParams(-1,dp(13)))
        lossLabel=label("MONEY LOST —",13f,red).also{content.addView(it)}
        lossBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {
            max=100;progressTintList=android.content.res.ColorStateList.valueOf(red)
        }
        content.addView(lossBar,LinearLayout.LayoutParams(-1,dp(13)))
        content.addView(label("ACTIVE POSITIONS",17f))
        marketCount=label("MARKETS MONITORED —",12f,muted).also{content.addView(it)}
        activePositions=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        content.addView(activePositions)
        content.addView(label("TRADE LOGS",17f))
        content.addView(button("COPY LOGS") {copyLogs()})
        content.addView(button("DOWNLOAD LIVE PRICE DATA") {downloadLiveTrace()})
        logs=label("—",11f,muted).apply {gravity=Gravity.START}.also{content.addView(it)}
        if(Build.VERSION.SDK_INT>=33&&ContextCompat.checkSelfPermission(
            this,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        refresh()
        handler.removeCallbacks(refreshTimer)
        handler.postDelayed(refreshTimer,3000)
        handler.removeCallbacks(runtimeTimer)
        handler.post(runtimeTimer)
        if(!ledger.status().active)refreshKalshi(false)
    }

    private fun money(cents:Long):String="$"+BigDecimal(cents)
        .movePointLeft(2).setScale(2,RoundingMode.UNNECESSARY).toPlainString()
    private fun refreshPositions(){
        val trades=ledger.activeTrades()
        val count=KalshiPhoneTradingService.monitoredMarketCount()
        marketCount.text="MARKETS MONITORED "+(count?.toString()?:"—")+" · POSITIONS "+trades.count{it.status!="CLAIMED"}
        activePositions.removeAllViews()
        if(trades.isEmpty()){
            activePositions.addView(label("No open positions",13f,muted))
            return
        }
        val now=System.currentTimeMillis()
        for(t in trades){
            val coin=KalshiPatternCatalog.coinFor(t.ticker)?:t.ticker
            val direction=if(t.side=="YES")"UP" else "DOWN"
            activePositions.addView(label("$coin · $direction · #${t.rule}",17f))
            activePositions.addView(label(t.ticker,11f,muted))
            if(t.status=="CLAIMED"){
                activePositions.addView(label("ENTRY PENDING · AWAITING VERIFIED FILL",12f,muted))
                continue
            }
            val spent=t.paidMicros+t.feeMicros
            val q=KalshiPhoneTradingService.positionQuote(t.ticker)
            val qty=t.remaining?.toBigDecimalOrNull()
            val fresh=q!=null && now-q.observedAt in 0L..75_000L && now<q.closeAt
            if(!fresh||q==null||qty==null||qty.signum()<0||t.status!="OPEN"){
                activePositions.addView(label("INVESTED "+money(BigDecimal(spent).movePointLeft(4).setScale(0,RoundingMode.HALF_UP).longValueExact())+" · P/L —",14f))
                activePositions.addView(label(if(t.status=="EXIT_PENDING")"EXIT PENDING · VERIFYING FILLS" else "WAITING FOR FRESH QUOTE",12f,muted))
                continue
            }
            val bid=if(t.side=="YES")q.yesBid else q.noBid
            val value=bid.multiply(qty).movePointRight(4).setScale(0,RoundingMode.DOWN).longValueExact()
            val pnl=BigDecimal(t.returnedMicros+value-spent).movePointLeft(4).setScale(0,RoundingMode.HALF_UP).longValueExact()
            val invested=BigDecimal(spent).movePointLeft(4).setScale(0,RoundingMode.HALF_UP).longValueExact()
            activePositions.addView(label("INVESTED "+money(invested)+"    "+(if(pnl>=0)"+" else "-")+money(kotlin.math.abs(pnl)),16f,if(pnl>=0)green else red))
            val age=(now-q.observedAt)/1000
            val secondsLeft=((q.closeAt-now)/1000).coerceAtLeast(0L)
            activePositions.addView(label("EST. P/L · BEFORE EXIT FEES · QUOTE ${age}s OLD · ${secondsLeft/60}m ${secondsLeft%60}s LEFT",11f,muted))
        }
    }
    private fun refresh(){
        if(!unlocked||!::balance.isInitialized)return
        val s=ledger.status()
        val recent=s.updated>0L && System.currentTimeMillis()-s.updated<90_000L
        state.text=when {
            checkingBalance -> "REFRESHING KALSHI BALANCE"
            s.locked && KalshiPhoneTradingService.isWorkerRunning() && ledger.hasUnresolvedPattern() -> "NEW ENTRIES LOCKED · POSITION NEEDS ATTENTION · ${s.reason}"
            s.locked && ledger.hasUnresolvedPattern() -> "LOCKED · CHECK UNRESOLVED POSITION IN KALSHI · ${s.reason}"
            s.locked -> "FORCE STOP · ${s.reason}"
            s.active && !KalshiPhoneTradingService.isWorkerRunning() -> "TRADING INACTIVE · WORKER NOT RUNNING"
            s.active && KalshiPhoneApi.inRateLimitCooldown() -> "API COOLDOWN · WAITING TO RESUME"
            s.active && ledger.dailyProfitReached() -> "DAILY PROFIT TARGET REACHED · RESUMES NEXT UTC DAY"
            !s.active && KalshiPhoneTradingService.isWorkerRunning() && ledger.hasUnresolvedPattern() -> "STOPPING NEW ENTRIES · MANAGING OPEN POSITION"
            s.active && !inTradingWindow() -> "WAITING FOR TRADING WINDOW"
            s.active && s.reason=="FUNDING_PENDING" -> "PREPARING TRADE BUDGET · NEW ENTRIES PAUSED"
            s.active && s.reason=="FUNDING_UNAVAILABLE" -> "TRADE BUDGET NOT AVAILABLE ON EXCHANGE"
            s.active && s.reason=="PATTERN_ACCOUNTING_PENDING" -> "ORDER CONFIRMED · VERIFYING FILLS · NEW ENTRIES PAUSED"
            s.active && !recent -> "TRADER RUNNING · BALANCE STALE"
            s.active -> "TRADING ACTIVE"
            s.reason=="LIVE_PATTERN_EXECUTION_NOT_READY" -> "LIVE PATTERN EXECUTION DISABLED ON SERVER · NO ORDERS SENT"
            s.reason=="VERCEL_SERVER_UPDATE_PENDING" ->
                "VERCEL UPDATE PENDING · SERVER STILL ON OLD VERSION"
            s.reason=="VERCEL_API_NOT_PUBLISHED" ->
                "VERCEL API NOT PUBLISHED"
            s.reason=="NETWORK_TIMEOUT" ->
                "NETWORK TIMEOUT · TAP REFRESH"
            s.reason=="VERCEL_CHECK_ENDPOINT_NOT_DEPLOYED" ->
                "VERCEL SERVER UPDATE REQUIRED"
            s.reason=="ORDER_AUTH_REQUIRED" ->
                "KALSHI CONNECTED · PRESS START FOR PASSWORD"
            s.reason=="PASSWORD_NOT_CONFIGURED" ->
                "TRADING PASSWORD NOT SET IN VERCEL"
            s.reason=="TRADING_SESSION_REAUTH_REQUIRED" -> "AUTHORIZATION EXPIRING · PRESS START TO REAUTHORIZE"
            s.reason=="TRADING_PASSWORD_REQUIRED" ->
                "PRESS START TO ENTER TRADING PASSWORD"
            s.reason=="KALSHI_API_KEY_REJECTED" ->
                "KALSHI API KEY ID OR SIGNATURE REJECTED"
            s.reason=="KALSHI_PRIVATE_KEY_FORMAT_ERROR" ->
                "KALSHI SERVER CREDENTIAL ERROR"
            s.reason.startsWith("KALSHI_") ->
                "KALSHI ERROR · ${s.reason}"
            s.reason.startsWith("PHONE_") ->
                "PHONE NETWORK ERROR · ${s.reason}"
            s.reason.startsWith("LOCAL_") ->
                "PHONE KEYSTORE ERROR · ${s.reason}"
            s.reason.startsWith("VERCEL_") ->
                "VERCEL CONNECTION FAILED · ${s.reason}"
            !recent && s.reason.contains("_ERROR_") -> "CONNECTION ERROR · ${s.reason}"
            !recent -> "NO FRESH BALANCE · TAP REFRESH"
            else -> "STOPPED · KALSHI BALANCE VERIFIED"
        }
        state.setTextColor(if(s.active&&recent&&KalshiPhoneTradingService.isWorkerRunning())green else if(s.locked)red else muted)
        balance.text=s.equity?.let{money(it)}?:"—"
        balanceAge.text=if(s.updated<=0L)"BALANCE NOT YET VERIFIED" else
            (if(recent)"VERIFIED " else "STALE · LAST VERIFIED ")+java.time.Instant.ofEpochMilli(s.updated)
                .atZone(ZoneId.of("America/New_York")).toLocalTime().withNano(0).toString()+" ET"
        val manual=ledger.liveBalance()
        val target=ledger.dailyStake()
        wager.text="MAX TRADE AMOUNT  "+(if(manual>0)money(target) else "—")+
            (if(manual>0 && target<KalshiAdaptiveBtcStrategy.MIN_BUDGET_CENTS)" · BELOW WHOLE-CONTRACT ORDER COST" else "")
        liveSettingsLabel.text="TRADING BALANCE  "+(if(manual>0)money(manual) else "SET REQUIRED")+"  ·  30% DAILY COMPOUNDING · +5% DAILY TARGET · 90¢ TP · 10¢ SL"
        liveSettingsButton.isEnabled=!s.active&&!KalshiPhoneTradingService.isWorkerRunning()&&!authorizingStart&&!ledger.hasUnresolvedPattern()
        startButton.isEnabled=!KalshiPhoneTradingService.isWorkerRunning()&&!s.active&&!s.locked&&!authorizingStart&&!checkingBalance&&!KalshiOvernightBacktestService.running()
        stopButton.isEnabled=true
        recoveryButton.visibility=if(!s.active && !KalshiPhoneTradingService.isWorkerRunning() && ledger.hasUnresolvedPattern() && ledger.recoveryTargets().isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        recoveryButton.isEnabled=!checkingBalance&&!authorizingStart
        refreshRuntime()
        refreshPositions()
        val t=ledger.today()
        counts.text="WINS ${t.wins}        LOSSES ${t.losses}"
        gainLabel.text="MONEY MADE  "+money(t.profit)
        lossLabel.text="MONEY LOST  "+money(t.loss)
        val total=t.profit+t.loss
        gainBar.progress=if(total>0)(t.profit*100/total).toInt() else 0
        lossBar.progress=if(total>0)(t.loss*100/total).toInt() else 0
        logs.text=ledger.recentEvents()
    }
    // The dashboard remains unlocked for this Activity instance only.
    // A new Activity starts locked; backgrounding does not re-prompt.
    override fun onDestroy(){
        handler.removeCallbacks(refreshTimer)
        handler.removeCallbacks(runtimeTimer)
        super.onDestroy()
    }
}
