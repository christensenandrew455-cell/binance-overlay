package com.decisionoverlay.checker

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** Pure ledger policy decisions, split out so they are unit-testable
 * without Android/SQLite. The SQL in [KalshiPhoneLedger] must agree. */
internal object KalshiLedgerRules {
    /** Legacy BTC85/adaptive rule; rows from the previous app version can
     * still be unresolved in the DB after upgrading to slow-bulk (95). */
    const val LEGACY_FAST_RULE_ID = 94
    /** Statuses whose aggregate row must reconcile against the exchange at
     * the next START. EXIT_PENDING and flat-after-sell OPEN rows included:
     * excluding rows with an exit_order (the old filter) stranded every
     * market that had ever sold — START stayed disabled forever and the
     * settlement P&L was never applied. */
    val RECOVERY_STATUSES = listOf("CLAIMED", "OPEN", "EXIT_PENDING")
    fun isRecoveryStatus(status: String) = status in RECOVERY_STATUSES
    /** Provisional sell can fill before buy fill-history accounting lands:
     * row is still CLAIMED (live 2026-12-18 16:23 EXIT_PENDING_ROW_MISMATCH). */
    fun canExitPendingFrom(status:String)=status in setOf("CLAIMED","OPEN","EXIT_PENDING")
    /** Buy accounting landing after a provisional exit must not reopen it. */
    fun statusAfterBuyAccounting(status:String)=if(status=="EXIT_PENDING")"EXIT_PENDING" else "OPEN"
    /** Rules whose CLAIMED/no-buy-order rows go through exchange review.
     * Slow-bulk claims are rule 95; filtering on 94 only (the old code)
     * made a crash between claim and buy receipt unrecoverable. */
    fun isFastReviewRule(ruleId: Int) =
        ruleId == LEGACY_FAST_RULE_ID || ruleId == KalshiSlowBulkStrategy.RULE_ID
    /** Rules whose settled P&L moves the session balance. 94 included so a
     * legacy row recovered after the upgrade is not silently dropped. */
    fun appliesToLiveBalance(ruleId: Int) = ruleId in setOf(
        Kalshi60LiveStrategy.RULE_ID, KalshiDailyBtcStrategy.RULE_ID, 93,
        LEGACY_FAST_RULE_ID, KalshiSlowBulkStrategy.RULE_ID)
    /** Safety locks that may clear once the exchange review proves no
     * unresolved bot orders remain. Drawdown/anchor locks never clear
     * here; they re-check against equity/anchor at START. */
    fun unlockableReviewReason(reason: String) = listOf(
        "FAST_ENTRY_REVIEW", "SLOWBULK_ENTRY_REVIEW", "SLOWBULK_EXIT_REVIEW",
        "PATTERN_ACCOUNTING_REVIEW", "PATTERN_SETTLEMENT_REVIEW",
        "PATTERN_WORKER_REVIEW", "UNRESOLVED_POSITION_REVIEW", "SLOWBULK_FAST_SELL_REVIEW", "SLOWBULK_FAST_RESULT_REVIEW",
        "UNKNOWN_ORDER", "ORDER_UNCERTAIN", "MISSING_FILLS", "SETTLEMENT_REVIEW",
        // Live 2026-12-18 23:05: recovery settled +$0.03 cleanly but
        // this force reason was missing here, so START stayed locked.
        "SLOWBULK_SELL_STREAM_LOST", "SLOWBULK_FAST_SELL_UNKNOWN",
        "SLOWBULK_FAST_UNKNOWN", "SLOWBULK_FAST_RESULT_NO_MARKET",
        // Legacy pre-rename lock reasons persisted by the old build:
        // an upgraded phone must still be able to recover from them.
        "DEADZONE_ENTRY_REVIEW", "DEADZONE_EXIT_REVIEW",
        "DEADZONE_FAST_SELL_REVIEW", "DEADZONE_FAST_RESULT_REVIEW",
        "DEADZONE_SELL_STREAM_LOST", "DEADZONE_FAST_SELL_UNKNOWN",
        "DEADZONE_FAST_UNKNOWN", "DEADZONE_FAST_RESULT_NO_MARKET"
    ).any { reason.startsWith(it) }
    /** Migration guard: ALTER only when the column is actually absent.
     * Version-number checks alone double-added `percent` when upgrading
     * from schema <=3, whose CREATE already includes it. */
    fun needsColumn(existing: Set<String>, column: String) = column !in existing
    /** Micro-dollars to cents, half-up (away from zero on .5). */
    fun pnlCents(netMicros: Long): Long =
        java.math.BigDecimal(netMicros).movePointLeft(4)
            .setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
}

/** Single-account, durable journal. Never stores API secrets. */
internal class KalshiPhoneLedger(context: Context) :
    SQLiteOpenHelper(context, "kalshi_phone_trades.db", null, 10) {
    val traceDirectory=java.io.File(context.applicationContext.filesDir,"kalshi-live-traces")
    @Volatile var liveTrace:KalshiLivePriceTrace?=null
    private val zone = ZoneId.of("America/New_York")
    private val livePrefs=context.applicationContext.getSharedPreferences("kalshi_live_60_settings",Context.MODE_PRIVATE)
    @Synchronized fun liveBalance():Long=readableDatabase.rawQuery("SELECT balance_cents FROM live_settings WHERE id=1",null).use{check(it.moveToFirst());it.getLong(0)}
    @Synchronized fun selectedPercent():Int=readableDatabase.rawQuery("SELECT percent FROM live_settings WHERE id=1",null).use{check(it.moveToFirst());it.getInt(0)}
    /** Custom = virtual test; full = real. Chosen % both. */
    @Synchronized fun isCustomMode():Boolean=readableDatabase.rawQuery("SELECT custom_mode FROM live_settings WHERE id=1",null).use{check(it.moveToFirst());it.getInt(0)!=0}
    @Synchronized fun effectivePercent():Double=
        KalshiSlowBulkStrategy.effectivePercent(liveBalance(),isCustomMode(),selectedPercent())
    /** First trading day (first START on this strategy) is exempt
     * from the $2,000/day profit cutoff; every later day is capped. */
    @Synchronized fun firstTradingDay():String=readableDatabase.rawQuery("SELECT first_day FROM daily_settings WHERE id=1",null).use{check(it.moveToFirst());it.getString(0)?:""}
    @Synchronized fun isFirstDay(now:Instant=Instant.now()):Boolean=
        firstTradingDay()==KalshiSlowBulkStrategy.day(now)
    @Synchronized fun dailyNetCents(now:Instant=Instant.now()):Long{
        val db=readableDatabase
        var net=strategyNet(db,now)
        // Sold flat but not yet settlement-accounted: realized P&L
        // already counts toward the $2,000/day cutoff before the
        // next market arms (no overshoot by one market).
        val date=now.atZone(zone).toLocalDate()
        val from=date.atStartOfDay(zone).toInstant().toEpochMilli()
        val to=date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        db.rawQuery("""SELECT paid_micros,fees_micros,returned_micros,remaining
            FROM pattern_orders WHERE status IN ('OPEN','EXIT_PENDING')
            AND rule_id IN (?,?) AND created>=? AND created<?""",
            arrayOf(KalshiLedgerRules.LEGACY_FAST_RULE_ID.toString(),
                KalshiSlowBulkStrategy.RULE_ID.toString(),
                from.toString(),to.toString())).use{rows->
            while(rows.moveToNext()){
                val remaining=rows.getString(3)?.toBigDecimalOrNull()
                if(remaining!=null&&remaining.signum()==0&&rows.getLong(2)>0L)
                    net+=KalshiLedgerRules.pnlCents(rows.getLong(2)-rows.getLong(0)-rows.getLong(1))
            }
        }
        return net
    }
    /** Manual watch-mode switch (Andrew 2026-12-18): false=Regular
     * (phone watches, server on at 35), true=Server Only (server stream
     * armed all market, detects hit-20 itself). Persisted preference,
     * default Regular, survives STOP so the switch stays where he left it. */
    /** STOP reset, always: percent/anchor/wager forgotten; next START asks
     * full/custom + percent fresh (5% pre-selected). If a position is still
     * unresolved its pattern_orders record AND balance_cents are kept so
     * settlement accounting at next START reconcile is not corrupted; the
     * kept balance is never traded on without a fresh START selection
     * (saveLiveSettings refuses while unresolved). */
    @Synchronized fun resetSessionSelectionIfFlat(){
        // A pending funding transfer is unresolved too: clearing the
        // balance under it corrupts the session accounting it belongs to.
        val unresolved=hasUnresolvedPattern()||pending().isNotEmpty()||fundingPending()!=null
        // Every caller means STOP. Deactivate here, not just in stop():
        // the dashboard resets before the service STOP lands, and a still-
        // active worker must not place a new buy in that window.
        writableDatabase.execSQL("UPDATE state SET active=0,wager=0 WHERE id=1")
        if(unresolved){
            writableDatabase.execSQL("UPDATE live_settings SET session_anchor=0,percent=${KalshiSlowBulkStrategy.DEFAULT_PERCENT} WHERE id=1")
            log("SESSION_RESET","percent/anchor reset; unresolved position record kept, settles on Kalshi; reconcile at next START before any new selection")
        }else{
            writableDatabase.execSQL("UPDATE live_settings SET balance_cents=0,session_anchor=0,percent=${KalshiSlowBulkStrategy.DEFAULT_PERCENT} WHERE id=1")
            log("SESSION_RESET","custom balance cleared; next start asks full/custom and percent (5% pre-selected)")
        }
    }
    /** Log every unresolved trade left open by a hard STOP. */
    @Synchronized fun logStopLeftOpen(){
        for(t in activeTrades())
            log("STOP_POSITION_LEFT_OPEN","market=${t.ticker} side=${t.side} status=${t.status} remaining=${t.remaining} paidMicros=${t.paidMicros} feesMicros=${t.feeMicros} returnedMicros=${t.returnedMicros}; no further orders; settles on Kalshi on its own; reconcile at next START")
        if(fundingPending()!=null)log("STOP_FUNDING_LEFT_PENDING","funding transfer record kept; reconcile at next START; no new orders")
    }
    @Synchronized fun saveLiveSettings(balance:Long,percent:Int=KalshiSlowBulkStrategy.DEFAULT_PERCENT,custom:Boolean=false){
        require(percent in KalshiSlowBulkStrategy.PERCENTS)
        check(!status().active&&!KalshiPhoneTradingService.isWorkerRunning()&&(!hasUnresolvedPattern()||restartResumableOnly()))
        require(balance in 1L..9_007_199_254_740_991L)
        val db=writableDatabase
        db.beginTransaction()
        try{
            val previous=liveBalance()
            val anchor=sessionAnchor()
            val today=KalshiSlowBulkStrategy.day()
            val saved=db.rawQuery("SELECT day,opening_cents FROM daily_settings WHERE id=1",null).use{
                check(it.moveToFirst());Pair(it.getString(0),it.getLong(1))
            }
            db.execSQL("UPDATE live_settings SET balance_cents=?,trail_cents=0,session_anchor=?,percent=?,custom_mode=?,session_started_ms=? WHERE id=1",
                arrayOf(balance,if(anchor<=0||previous!=balance)balance else anchor,percent,if(custom)1 else 0,System.currentTimeMillis()))
            // Changing the session allocation must not clear the same-day cutoff.
            if(saved.first!=today||saved.second<=0L)setDayStake(db,today,balance)
            // First START ever on this strategy stamps the exempt first day.
            db.execSQL("UPDATE daily_settings SET first_day=? WHERE id=1 AND (first_day IS NULL OR first_day='')",arrayOf(today))
            db.execSQL("UPDATE state SET wager=? WHERE id=1",arrayOf(KalshiSlowBulkStrategy.stakeFor(balance,custom,percent)))
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
        log("SESSION_BUDGET","selectedCents=$balance mode=${if(custom)"CUSTOM_TEST" else "FULL"} percent=$percent firstDay=${isFirstDay()} nextStakeCents=${KalshiSlowBulkStrategy.stakeFor(balance,custom,percent)}")
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE state (
            id INTEGER PRIMARY KEY CHECK(id=1),
            active INTEGER NOT NULL, locked INTEGER NOT NULL, anchor INTEGER NOT NULL,
            wager INTEGER NOT NULL, equity INTEGER, cash INTEGER, updated INTEGER, reason TEXT)""")
        db.execSQL("INSERT INTO state(id,active,locked,anchor,wager,reason) VALUES (1,0,0,0,0,'STOPPED')")
        db.execSQL("""CREATE TABLE orders(
            ticker TEXT PRIMARY KEY, outcome TEXT NOT NULL, client_id TEXT NOT NULL UNIQUE,
            count INTEGER NOT NULL, status TEXT NOT NULL, order_id TEXT, created INTEGER NOT NULL,
            settled INTEGER, paid_cents INTEGER, fees_cents INTEGER, pnl_cents INTEGER, returned_cents INTEGER)""")
        db.execSQL("""CREATE TABLE audit (
            id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, name TEXT NOT NULL, message TEXT NOT NULL)""")
        createPatternJournal(db)
        createFundingJournal(db)
        createLiveSettings(db)
        createDailySettings(db)
    }
    private fun createLiveSettings(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE IF NOT EXISTS live_settings(id INTEGER PRIMARY KEY CHECK(id=1),balance_cents INTEGER NOT NULL,trail_cents INTEGER NOT NULL,session_anchor INTEGER NOT NULL DEFAULT 0,percent INTEGER NOT NULL DEFAULT ${KalshiSlowBulkStrategy.DEFAULT_PERCENT},session_started_ms INTEGER NOT NULL DEFAULT 0,custom_mode INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("INSERT OR IGNORE INTO live_settings(id,balance_cents,trail_cents) VALUES(1,?,?)",arrayOf(livePrefs.getLong("balanceCents",0L),livePrefs.getInt("trailCents",Kalshi60LiveStrategy.DEFAULT_TRAIL)))
    }
    private fun createDailySettings(db:SQLiteDatabase){
        db.execSQL("CREATE TABLE IF NOT EXISTS daily_settings(id INTEGER PRIMARY KEY CHECK(id=1),day TEXT NOT NULL,opening_cents INTEGER NOT NULL,paused INTEGER NOT NULL DEFAULT 0,first_day TEXT NOT NULL DEFAULT '')")
        db.execSQL("INSERT OR IGNORE INTO daily_settings(id,day,opening_cents) VALUES(1,'',0)")
    }
    private fun setDayStake(db:SQLiteDatabase,day:String,opening:Long){
        db.execSQL("UPDATE daily_settings SET day=?,opening_cents=?,paused=0 WHERE id=1",arrayOf(day,opening))
        db.execSQL("UPDATE state SET wager=? WHERE id=1",arrayOf(KalshiSlowBulkStrategy.stakeFor(opening,isCustomMode(),selectedPercent())))
    }
    @Synchronized fun dailyStake(now:Instant=Instant.now()):Long =
        KalshiSlowBulkStrategy.stakeFor(liveBalance(),isCustomMode(),selectedPercent())
    @Synchronized fun refreshDailyStake(now:Instant=Instant.now()):Boolean {
        val today=KalshiSlowBulkStrategy.day(now)
        val db=writableDatabase
        db.beginTransaction()
        try {
            val old=db.rawQuery("SELECT day FROM daily_settings WHERE id=1",null).use{check(it.moveToFirst());it.getString(0)}
            if(old==today){db.setTransactionSuccessful();return false}
            setDayStake(db,today,liveBalance())
            db.setTransactionSuccessful()
            return true
        }finally{db.endTransaction()}
    }
    @Synchronized fun sessionAnchor():Long=readableDatabase.rawQuery("SELECT session_anchor FROM live_settings WHERE id=1",null).use{check(it.moveToFirst());it.getLong(0)}
    @Synchronized fun dailyProfitReached(now:Instant=Instant.now()):Boolean {
        val paused=readableDatabase.rawQuery("SELECT day,paused FROM daily_settings WHERE id=1",null).use{
            check(it.moveToFirst());it.getString(0)==KalshiSlowBulkStrategy.day(now)&&it.getInt(1)!=0
        }
        return paused||KalshiSlowBulkStrategy.dailyCutoffHit(dailyNetCents(now),isFirstDay(now))
    }
    @Synchronized fun dailyCutoffReason(now:Instant=Instant.now()):String? {
        val today=KalshiSlowBulkStrategy.day(now)
        val row=readableDatabase.rawQuery("SELECT day,opening_cents,paused FROM daily_settings WHERE id=1",null).use{
            check(it.moveToFirst());Triple(it.getString(0),it.getLong(1),it.getInt(2))
        }
        if(row.first==today&&row.third!=0)return "DAILY_PROFIT_CUTOFF"
        return if(KalshiSlowBulkStrategy.dailyCutoffHit(dailyNetCents(now),isFirstDay(now)))
            "DAILY_PROFIT_CUTOFF" else null
    }
    private fun strategyNet(db:SQLiteDatabase,now:Instant):Long {
        val date=now.atZone(zone).toLocalDate()
        val from=date.atStartOfDay(zone).toInstant().toEpochMilli()
        val to=date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        // Legacy rule-94 settlements the same day count toward the cutoff
        // too; upgrading mid-day must not erase the day's realized net.
        return db.rawQuery("SELECT COALESCE(SUM(pnl_cents),0) FROM pattern_orders WHERE status='SETTLED' AND rule_id IN (?,?) AND settled>=? AND settled<?",
            arrayOf(KalshiLedgerRules.LEGACY_FAST_RULE_ID.toString(),KalshiSlowBulkStrategy.RULE_ID.toString(),from.toString(),to.toString())).use{check(it.moveToFirst());it.getLong(0)}
    }
    /** Confirmed fills and settlement only. Net P/L includes actual fees. */
    private fun applyLivePnl(db:SQLiteDatabase,ruleId:Int,pnl:Long,settledAt:Long=System.currentTimeMillis()){
        if(!KalshiLedgerRules.appliesToLiveBalance(ruleId))return
        val before=db.rawQuery("SELECT balance_cents FROM live_settings WHERE id=1",null).use{check(it.moveToFirst());it.getLong(0)}
        val now=Instant.now()
        val day=KalshiSlowBulkStrategy.day(now)
        val saved=db.rawQuery("SELECT day,opening_cents,paused FROM daily_settings WHERE id=1",null).use{
            check(it.moveToFirst());Triple(it.getString(0),it.getLong(1),it.getInt(2))
        }
        // A settlement after midnight belongs to the new Eastern day.
        val after=Kalshi60LiveStrategy.balanceAfterTrade(before,pnl)
        if(saved.first!=day||saved.second<=0L)setDayStake(db,day,if(KalshiSlowBulkStrategy.day(Instant.ofEpochMilli(settledAt))==day)before else after)
        db.execSQL("UPDATE live_settings SET balance_cents=? WHERE id=1",arrayOf(after))
        db.execSQL("UPDATE state SET wager=? WHERE id=1",arrayOf(KalshiSlowBulkStrategy.stakeFor(after,isCustomMode(),selectedPercent())))
        if(KalshiLedgerRules.isFastReviewRule(ruleId)){
            val row=db.rawQuery("SELECT opening_cents,paused FROM daily_settings WHERE id=1",null).use{check(it.moveToFirst());Pair(it.getLong(0),it.getInt(1))}
            val net=strategyNet(db,now)
            val reason=KalshiSlowBulkStrategy.cutoff(row.first,net,isFirstDay(now))
            log("DAILY_NET","day=$day openingCents=${row.first} netCents=$net balanceCents=$after firstDay=${isFirstDay(now)} nextStakeCents=${KalshiSlowBulkStrategy.stakeFor(after,isCustomMode(),selectedPercent())}")
            if(reason!=null&&row.second==0){
                db.execSQL("UPDATE daily_settings SET paused=1 WHERE id=1")
                log(reason,"day=$day openingCents=${row.first} realizedNetCents=$net capCents=${KalshiSlowBulkStrategy.DAILY_PROFIT_CAP_CENTS}; no new entries until midnight Eastern")
            }
        }
        log("LIVE_BALANCE","beforeCents=$before netPnlCents=$pnl balanceCents=$after")
    }
    private fun createPatternJournal(db:SQLiteDatabase){
        db.execSQL("""CREATE TABLE IF NOT EXISTS pattern_orders(
            ticker TEXT PRIMARY KEY, outcome TEXT NOT NULL, rule_id INTEGER NOT NULL, mirrored INTEGER NOT NULL,
            status TEXT NOT NULL, created INTEGER NOT NULL, buy_order TEXT, exit_order TEXT,
            quantity TEXT, remaining TEXT, paid_micros INTEGER NOT NULL DEFAULT 0,
            fees_micros INTEGER NOT NULL DEFAULT 0, returned_micros INTEGER NOT NULL DEFAULT 0,
            settled INTEGER, pnl_cents INTEGER)""")
    }
    private fun addColumnIfMissing(db:SQLiteDatabase,table:String,column:String,ddl:String){
        val existing=db.rawQuery("PRAGMA table_info($table)",null).use{rows->
            val names=mutableSetOf<String>()
            while(rows.moveToNext())names.add(rows.getString(1))
            names
        }
        if(KalshiLedgerRules.needsColumn(existing,column))
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $ddl")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, next: Int) {
        // All CREATEs are IF NOT EXISTS and every ALTER is PRAGMA-guarded:
        // upgrading from schema <=3 creates live_settings already carrying
        // session_anchor/percent, so version-range ALTERs (the old code)
        // crashed with duplicate-column and made the DB unopenable.
        createPatternJournal(db)
        createFundingJournal(db)
        createLiveSettings(db)
        createDailySettings(db)
        addColumnIfMissing(db,"daily_settings","paused","INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db,"live_settings","session_anchor","INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db,"live_settings","percent","INTEGER NOT NULL DEFAULT ${KalshiSlowBulkStrategy.DEFAULT_PERCENT}")
        addColumnIfMissing(db,"live_settings","session_started_ms","INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db,"live_settings","custom_mode","INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db,"daily_settings","first_day","TEXT NOT NULL DEFAULT ''")
        if(old<7)db.execSQL("UPDATE daily_settings SET day='',opening_cents=0,paused=0 WHERE id=1")
    }
    private fun createFundingJournal(db:SQLiteDatabase){
        db.execSQL("""CREATE TABLE IF NOT EXISTS funding_pending(
            id INTEGER PRIMARY KEY CHECK(id=1),client_id TEXT NOT NULL,
            source INTEGER NOT NULL,destination INTEGER NOT NULL,amount_cents INTEGER NOT NULL)""")
    }
    data class FundingPending(val clientId:String,val source:Int,val destination:Int,val amountCents:Long)
    @Synchronized fun fundingPending():FundingPending? {
        readableDatabase.rawQuery("SELECT client_id,source,destination,amount_cents FROM funding_pending WHERE id=1",null).use{
            return if(it.moveToFirst())FundingPending(it.getString(0),it.getInt(1),it.getInt(2),it.getLong(3)) else null
        }
    }
    @Synchronized fun recordFundingPending(p:FundingPending){
        require(p.source in 0..100 && p.destination in 0..100 && p.source!=p.destination &&
            p.amountCents in 1L..60000L && Regex("^[0-9a-fA-F-]{36}$").matches(p.clientId))
        // A CLAIMED (armed, no buy yet) market row always exists while
        // trading; only an OPEN/EXIT_PENDING position blocks funding.
        // The old hasUnresolvedPattern() check threw "Check failed."
        // every funding cycle live 2027-01-01, transfer never recorded.
        check(fundingPending()==null && status().active && !status().locked && !hasOpenPattern()){"FUNDING_RECORD_BLOCKED"}
        writableDatabase.execSQL("INSERT INTO funding_pending(id,client_id,source,destination,amount_cents) VALUES(1,?,?,?,?)",
            arrayOf(p.clientId,p.source,p.destination,p.amountCents))
        log("FUNDING_PENDING","clientId=${p.clientId} source=${p.source} destination=${p.destination} amountCents=${p.amountCents}")
    }
    @Synchronized fun clearFundingPending(p:FundingPending,result:String){
        check(fundingPending()==p)
        val st=writableDatabase.compileStatement("DELETE FROM funding_pending WHERE id=1 AND client_id=?")
        st.use{it.bindString(1,p.clientId);check(it.executeUpdateDelete()==1){"FUNDING_CLEAR_RACE clientId=${p.clientId}"}}
        log("FUNDING_RESOLVED","clientId=${p.clientId} result=$result")
    }
    @Synchronized fun hasOpenPattern():Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM pattern_orders WHERE status IN ('OPEN','EXIT_PENDING') LIMIT 1",null)
            .use{return it.moveToFirst()}
    }
    @Synchronized fun hasPatternMarket(ticker:String):Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM pattern_orders WHERE ticker=?",arrayOf(ticker))
            .use {return it.moveToFirst()}
    }
    @Synchronized fun hasUnresolvedPattern():Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM pattern_orders WHERE status IN ('CLAIMED','OPEN','EXIT_PENDING') LIMIT 1",null)
            .use{return it.moveToFirst()}
    }
    /** STOP -> START in the SAME market (Andrew 2027-01-02): the claim
     * row armed for the current market survives STOP. It is resumable
     * when it is the ONLY unresolved row, was claimed inside this
     * 15-minute market, and the START exchange review has just proved
     * its state (no order yet / position open / already traded). The
     * row itself stays the once-per-market guard: resuming reuses it,
     * never inserts a second claim that could double-buy. Older or
     * multiple unresolved rows still block START for settlement
     * review, exactly as before. */
    @Synchronized fun restartResumableOnly(nowMs:Long=System.currentTimeMillis()):Boolean {
        readableDatabase.rawQuery(
            "SELECT status,created FROM pattern_orders WHERE status IN ('CLAIMED','OPEN','EXIT_PENDING')",null
        ).use{c->
            if(!c.moveToFirst())return false
            if(c.getString(0) !in setOf("CLAIMED","OPEN"))return false
            if(nowMs-c.getLong(1) !in 0L..900_000L)return false
            return !c.moveToNext()
        }
    }
    /** Reuse the surviving claim row for this market on restart.
     * True only for that exact row; the caller seeds lock/verdict
     * from restartSeed and arms with the newly chosen stake. */
    @Synchronized fun resumeFastClaim(ticker:String):Boolean {
        if(!status().active||status().locked||fundingPending()!=null)return false
        readableDatabase.rawQuery(
            "SELECT 1 FROM pattern_orders WHERE ticker=? AND status IN ('CLAIMED','OPEN')",arrayOf(ticker)
        ).use{return it.moveToFirst()&&restartResumableOnly()}
    }
    data class RestartSeed(val side:String?,val hitAtMs:Long,val classified:Boolean,
        val eligible:Boolean,val reason:String?,val attachedOrder:String?)
    /** Lock/verdict persisted before STOP: locked side lives in the
     * claim row outcome (bindFastSide at lock), hit time and the
     * first-leave verdict in the audit log. Restart seeds from these
     * so a side that already hit 10c stays locked and a first leave
     * that already decided (filtered) is never re-decided. */
    @Synchronized fun restartSeed(ticker:String):RestartSeed {
        var side:String?=null;var attached:String?=null
        readableDatabase.rawQuery(
            "SELECT outcome,buy_order FROM pattern_orders WHERE ticker=?",arrayOf(ticker)
        ).use{c->if(c.moveToFirst()){side=c.getString(0)?.takeIf{it=="YES"||it=="NO"}
            attached=if(c.isNull(1))null else c.getString(1)}}
        var hitAtMs=0L;var classified=false;var eligible=false;var reason:String?=null
        readableDatabase.rawQuery(
            "SELECT name,message FROM audit WHERE name IN ('SLOWBULK_HIT20','SLOWBULK_CLASSIFIED') AND message LIKE ? ORDER BY id",
            arrayOf("market=$ticker %")
        ).use{c->while(c.moveToNext()){
            val msg=c.getString(1)
            if(c.getString(0)=="SLOWBULK_HIT20"){
                if(side==null)side=msg.substringAfter(" side=","").substringBefore(' ')
                    .takeIf{it=="YES"||it=="NO"}
                hitAtMs=msg.substringAfter(" hitAtMs=","0").substringBefore(' ')
                    .toLongOrNull()?:hitAtMs
            }else{
                classified=true
                eligible=msg.substringAfter(" eligible=","").substringBefore(' ')=="true"
                reason=msg.substringAfter(" reason=","").substringBefore(' ')
                    .takeIf{it.isNotBlank()&&it!="null"}
                hitAtMs=msg.substringAfter(" hit10AtMs=","0").substringBefore(' ')
                    .toLongOrNull()?.takeIf{it>0L}?:hitAtMs
            }
        }}
        return RestartSeed(side,hitAtMs,classified,eligible,reason,attached)
    }
    @Synchronized fun claimPattern(ticker:String,rule:KalshiPatternCatalog.Rule):Boolean {
        if(!status().active||status().locked||fundingPending()!=null||hasMarket(ticker)||hasPatternMarket(ticker)||hasUnresolvedPattern()||pending().isNotEmpty())return false
        // Check-then-insert across ledger instances can race; the ticker
        // primary key is the real guard, a lost race is simply no claim.
        try{
            writableDatabase.execSQL("INSERT INTO pattern_orders(ticker,outcome,rule_id,mirrored,status,created) VALUES(?,?,?,?,'CLAIMED',?)",
                arrayOf(ticker,rule.side,rule.id,if(rule.mirrored)1 else 0,System.currentTimeMillis()))
        }catch(_:android.database.sqlite.SQLiteConstraintException){return false}
        log("PATTERN_CLAIM","market=$ticker rule=${rule.id} mirrored=${rule.mirrored} side=${rule.side}")
        return true
    }
    /** Read-only mirror of claimFastMarket gates: lets the worker rotate
     * an unarmed stream to arm the moment a stuck prior-market row clears,
     * instead of staying unarmed all market (live 2026-12-18 17:45). */
    @Synchronized fun canClaimFastMarket(ticker:String):Boolean =
        status().active&&!status().locked&&fundingPending()==null&&!hasMarket(ticker)&&
        !hasPatternMarket(ticker)&&!hasUnresolvedPattern()&&pending().isEmpty()
    /** Arm once before subscribing, so a lost server response can never be treated as no trade. */
    @Synchronized fun claimFastMarket(ticker:String):Boolean {
        if(!status().active||status().locked||fundingPending()!=null||hasMarket(ticker)||hasPatternMarket(ticker)||hasUnresolvedPattern()||pending().isNotEmpty())return false
        try{
            writableDatabase.execSQL("INSERT INTO pattern_orders(ticker,outcome,rule_id,mirrored,status,created) VALUES(?,?,?,0,\'CLAIMED\',?)",
                arrayOf(ticker,"PENDING",KalshiSlowBulkStrategy.RULE_ID,System.currentTimeMillis()))
        }catch(_:android.database.sqlite.SQLiteConstraintException){return false}
        log("PATTERN_CLAIM","market=$ticker rule=${KalshiSlowBulkStrategy.RULE_ID} server-armed")
        return true
    }
    /** Server-armed buy fired: record which side the claim became. */
    @Synchronized fun slowBulkFastOutcome(ticker:String,side:String){
        require(side in setOf("YES","NO"))
        // Definite server fill: adopt it whatever the local row
        // state (live 2027-01-01 FAST_OUTCOME_MISMATCH force-stopped
        // a filled position). Missing row is recreated OPEN.
        val st=writableDatabase.compileStatement(
            "UPDATE pattern_orders SET outcome=?,mirrored=?,status=CASE WHEN status IN ('CLAIMED','OPEN','EXIT_PENDING') THEN status ELSE 'OPEN' END WHERE ticker=?")
        val updated=st.use{it.bindString(1,side);it.bindLong(2,if(side=="NO")1L else 0L)
            it.bindString(3,ticker);it.executeUpdateDelete()}
        if(updated==0)writableDatabase.execSQL(
            "INSERT INTO pattern_orders(ticker,outcome,rule_id,mirrored,status,created) VALUES(?,?,?,?,'OPEN',?)",
            arrayOf(ticker,side,KalshiSlowBulkStrategy.RULE_ID,if(side=="NO")1 else 0,System.currentTimeMillis()))
    }
    @Synchronized fun releaseUnsubmittedFastClaim(ticker:String,reason:String){
        require(reason in setOf("STREAM_HTTP_409_FAST_ARM_TOO_EARLY","SERVER_CONFIRMED_IDLE"))
        val statement=writableDatabase.compileStatement("DELETE FROM pattern_orders WHERE ticker=? AND status='CLAIMED' AND outcome='PENDING' AND buy_order IS NULL AND rule_id IN (94,${KalshiSlowBulkStrategy.RULE_ID})")
        statement.use{it.bindString(1,ticker);check(it.executeUpdateDelete()==1)}
        log("FAST_ARM_RETRY","market=$ticker confirmed pre-stream rejection: $reason")
    }
    @Synchronized fun pendingFastReviews():List<String>{
        val out=mutableListOf<String>()
        readableDatabase.rawQuery("SELECT ticker FROM pattern_orders WHERE rule_id IN (94,${KalshiSlowBulkStrategy.RULE_ID}) AND status='CLAIMED' AND buy_order IS NULL AND exit_order IS NULL AND outcome IN ('PENDING','YES','NO')",null).use{while(it.moveToNext())out.add(it.getString(0))}
        return out
    }
    /** Returns false when the claim row is already gone/accounted
     * (settlement released it first): caller decides if that is a
     * phantom review to clear. Never check()-wedge the worker. */
    @Synchronized fun confirmLiveFastNoOrder(ticker:String):Boolean{
        if(!KalshiPhoneTradingService.isWorkerRunning()||ticker !in pendingFastReviews()){
            log("PATTERN_NO_FILL_ALREADY_ACCOUNTED","market=$ticker claim row not pending review; no update")
            return false
        }
        val st=writableDatabase.compileStatement("UPDATE pattern_orders SET status='NO_FILL' WHERE ticker=? AND rule_id IN (94,${KalshiSlowBulkStrategy.RULE_ID}) AND status='CLAIMED' AND buy_order IS NULL AND exit_order IS NULL")
        val updated=st.use{it.bindString(1,ticker);it.executeUpdateDelete()}
        if(updated!=1){
            log("PATTERN_NO_FILL_ALREADY_ACCOUNTED","market=$ticker claim row changed before update; no update")
            return false
        }
        log("PATTERN_NO_FILL","market=$ticker reason=EXCHANGE_REVIEW_CONFIRMED_NO_FILL")
        return true
    }
    @Synchronized fun confirmFastNoOrder(ticker:String){
        check(!status().active&&!KalshiPhoneTradingService.isWorkerRunning()&&ticker in pendingFastReviews())
        patternNoFill(ticker,"EXCHANGE_REVIEW_CONFIRMED_NO_FILL")
    }
    @Synchronized fun attachReviewedFastOrder(ticker:String,orderId:String,side:String){
        check(!status().active&&!KalshiPhoneTradingService.isWorkerRunning()&&ticker in pendingFastReviews())
        require(side in setOf("YES","NO")&&Regex("^[-A-Za-z0-9]{8,128}$").matches(orderId))
        val st=writableDatabase.compileStatement("UPDATE pattern_orders SET outcome=?,mirrored=?,buy_order=? WHERE ticker=? AND rule_id IN (94,${KalshiSlowBulkStrategy.RULE_ID}) AND status='CLAIMED' AND buy_order IS NULL AND outcome IN ('PENDING',?)")
        st.use{it.bindString(1,side);it.bindLong(2,if(side=="NO")1L else 0L);it.bindString(3,orderId);it.bindString(4,ticker);it.bindString(5,side);check(it.executeUpdateDelete()==1)}
        log("FAST_REVIEW_ORDER_FOUND","market=$ticker order=$orderId side=$side; settlement verification required")
    }
    @Synchronized fun unlockVerifiedFastReview(){
        val s=status()
        // Any review lock clears once recovery proves nothing unresolved
        // remains; FAST_ENTRY_REVIEW-only left slow-bulk review locks
        // (entry/exit/accounting) locked forever after a clean recovery.
        if(s.locked&&KalshiLedgerRules.unlockableReviewReason(s.reason)&&!s.active&&!hasUncertainOrders()&&fundingPending()==null&&(!hasUnresolvedPattern()||restartResumableOnly())){
            writableDatabase.execSQL("UPDATE state SET locked=0,active=0,reason='FAST_REVIEW_CLEARED' WHERE id=1")
            log("FAST_REVIEW_CLEARED","Exchange verified no unresolved bot orders. Daily and session limits retained; normal Start authorization required.")
        }
    }
    @Synchronized fun bindFastSide(ticker:String,side:String){
        require(side in setOf("YES","NO"))
        val statement=writableDatabase.compileStatement("UPDATE pattern_orders SET outcome=?,mirrored=? WHERE ticker=? AND status=\'CLAIMED\' AND outcome=\'PENDING\'")
        statement.use{it.bindString(1,side);it.bindLong(2,if(side=="NO")1L else 0L);it.bindString(3,ticker);check(it.executeUpdateDelete()==1)}
    }
    data class ActiveTrade(val ticker:String,val side:String,val rule:Int,val status:String,
        val remaining:String?,val paidMicros:Long,val feeMicros:Long,val returnedMicros:Long)
    /** Read-only dashboard snapshot, including unresolved entries and exits. */
    @Synchronized fun activeTrades():List<ActiveTrade> {
        val rows=mutableListOf<ActiveTrade>()
        readableDatabase.rawQuery(
            "SELECT ticker,outcome,rule_id,status,remaining,paid_micros,fees_micros,returned_micros FROM pattern_orders WHERE status IN ('CLAIMED','OPEN','EXIT_PENDING') ORDER BY created,ticker",null
        ).use { c ->
            while(c.moveToNext())rows.add(ActiveTrade(c.getString(0),c.getString(1),c.getInt(2),c.getString(3),
                if(c.isNull(4))null else c.getString(4),c.getLong(5),c.getLong(6),c.getLong(7)))
        }
        return rows
    }
    data class RecoveryTarget(val ticker:String,val orderId:String,val side:String)
    @Synchronized fun recoveryTargets():List<RecoveryTarget> {
        val result=mutableListOf<RecoveryTarget>()
        val db=readableDatabase
        // No exit_order filter: a flat-after-sell or EXIT_PENDING aggregate
        // row still has to settle/reconcile at the next START. buy_order is
        // the latest cycle's buy; recovery aggregates every cycle by
        // client-id prefix and only needs one real buy order as anchor.
        db.rawQuery("SELECT ticker,outcome,buy_order FROM pattern_orders WHERE status IN ('CLAIMED','OPEN','EXIT_PENDING')",null).use { rows ->
            while(rows.moveToNext()){
                val ticker=rows.getString(0)
                val side=rows.getString(1)
                var order=if(rows.isNull(2))null else rows.getString(2)
                if(order==null){
                    // Earlier app versions logged the confirmed receipt before persisting it.
                    db.rawQuery("SELECT message FROM audit WHERE name='PATTERN_ENTRY_RECEIPT' ORDER BY id DESC",null).use{logs->
                        while(logs.moveToNext()){
                            val m=logs.getString(0)
                            if(!m.startsWith("market=$ticker order="))continue
                            order=m.substringAfter(" order=").substringBefore(' ')
                            break
                        }
                    }
                }
                if(order!=null && side in setOf("YES","NO") && Regex("^[-A-Za-z0-9]{8,128}$").matches(order!!))
                    result.add(RecoveryTarget(ticker,order!!,side))
            }
        }
        return result
    }
    @Synchronized fun recordRecovered(t:RecoveryTarget,r:KalshiPhoneApi.RecoveredEntry):Long {
        require(!status().active && !KalshiPhoneTradingService.isWorkerRunning() &&
            r.ticker==t.ticker && r.orderId==t.orderId)
        require(recoveryTargets().contains(t))
        require(r.fill.quantity.signum()>0 && r.fill.notionalMicros>=0 && r.fill.feeMicros>=0 &&
            r.revenueMicros>=0 && r.settledAt>0)
        val pnl=KalshiLedgerRules.pnlCents(r.revenueMicros-r.fill.notionalMicros-r.fill.feeMicros)
        val db=writableDatabase
        db.beginTransaction()
        try{
            val row=db.rawQuery("SELECT rule_id,outcome FROM pattern_orders WHERE ticker=? AND status IN ('CLAIMED','OPEN','EXIT_PENDING')",arrayOf(t.ticker)).use{
                check(it.moveToFirst());Pair(it.getInt(0),it.getString(1))}
            check(row.second==t.side){"RECOVERY_SIDE_MISMATCH ticker=${t.ticker} ledgerSide=${row.second} targetSide=${t.side}"}
            // Exchange aggregate overwrites paid/fees/returned wholesale, so
            // partially-accounted cycles are never double-counted here.
            val st=db.compileStatement("""UPDATE pattern_orders SET status='SETTLED',buy_order=?,quantity=?,remaining='0',
                paid_micros=?,fees_micros=?,returned_micros=?,settled=?,pnl_cents=? WHERE ticker=? AND status IN ('CLAIMED','OPEN','EXIT_PENDING')""")
            st.use{
                it.bindString(1,r.orderId);it.bindString(2,r.fill.quantity.toPlainString())
                it.bindLong(3,r.fill.notionalMicros);it.bindLong(4,r.fill.feeMicros)
                it.bindLong(5,r.revenueMicros);it.bindLong(6,r.settledAt);it.bindLong(7,pnl)
                it.bindString(8,t.ticker)
                check(it.executeUpdateDelete()==1){"RECOVERY_ROW_CHANGED ticker=${t.ticker}"}
            }
            applyLivePnl(db,row.first,pnl,r.settledAt)
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
        log("PATTERN_RECOVERED","market=${t.ticker} order=${t.orderId} pnlCents=$pnl")
        return pnl
    }
    @Synchronized fun patternNoFill(ticker:String,reason:String){
        // Never mark no-fill over a recorded order: that would orphan a
        // real position and clear the unresolved block on new entries.
        val st=writableDatabase.compileStatement(
            "UPDATE pattern_orders SET status='NO_FILL' WHERE ticker=? AND status='CLAIMED' AND buy_order IS NULL AND exit_order IS NULL AND paid_micros=0")
        val updated=st.use{it.bindString(1,ticker);it.executeUpdateDelete()}
        if(updated==1)log("PATTERN_NO_FILL","market=$ticker reason=${reason.take(100)}")
        else log("PATTERN_NO_FILL_BLOCKED","market=$ticker reason=${reason.take(100)} row not an unsubmitted claim; left unresolved for exchange review")
    }
    /** Read-only missed entry audit. Use durable order status and known side, never a pending claim.
     * The audit result is deliberately separate from actual orders, P&L and balance.
     * Rule 94 only on purpose: the hypothetical is the legacy 85c entry;
     * slow-bulk (95) no-fills delete/keep the aggregate row, never NO_FILL.
     */
    data class MissedEntry(val ticker:String,val side:String,val reason:String)
    @Synchronized fun unresolvedMissedEntries():List<MissedEntry>{
        val out=mutableListOf<MissedEntry>()
        readableDatabase.rawQuery("""SELECT p.ticker,p.outcome,a.message FROM pattern_orders p
            JOIN audit a ON a.id=(SELECT MAX(n.id) FROM audit n WHERE n.name='PATTERN_NO_FILL'
                AND n.message LIKE 'market=' || p.ticker || ' reason=%')
            WHERE p.rule_id=94 AND p.status='NO_FILL' AND p.outcome IN ('YES','NO')
            AND NOT EXISTS(SELECT 1 FROM audit r WHERE r.name='MISSED_ENTRY_SETTLEMENT'
                AND r.message LIKE 'market=' || p.ticker || ' side=%')
            ORDER BY p.created,p.ticker""",null).use{c->
            while(c.moveToNext())out.add(MissedEntry(c.getString(0),c.getString(1),c.getString(2).substringAfter(" reason=")))
        }
        return out
    }
    @Synchronized fun missedEntrySettlement(entry:MissedEntry,result:String,closeMs:Long){
        require(result in setOf("YES","NO"))
        val winner=if(result==entry.side)"WIN" else "LOSS"
        val gross=if(winner=="WIN")15 else -85
        val already=readableDatabase.rawQuery("SELECT 1 FROM audit WHERE name='MISSED_ENTRY_SETTLEMENT' AND message LIKE ? LIMIT 1",
            arrayOf("market="+entry.ticker+" side=%")).use{it.moveToFirst()}
        if(!already)log("MISSED_ENTRY_SETTLEMENT","market=${entry.ticker} side=${entry.side} entryCents=85 reason=${entry.reason} closeMs=$closeMs officialResult=$result holdToSettlement=$winner hypotheticalGrossPerContractCents=$gross actualFill=0 feesExcluded=true managedStopAndReentry=NOT_SIMULATED")
    }
    @Synchronized fun patternReceiptRecorded(ticker:String,receipt:KalshiPhoneApi.PatternReceipt,exit:Boolean=false){
        val column=if(exit)"exit_order" else "buy_order"
        // Buy receipt: CLAIMED first cycle, OPEN on rebuy cycles (aggregate
        // row stays OPEN while flat between cycles); always track latest.
        val statuses=if(exit)"('EXIT_PENDING')" else "('CLAIMED','OPEN','EXIT_PENDING')"
        // A silently unmatched receipt loses the order id recovery needs.
        val st=writableDatabase.compileStatement("UPDATE pattern_orders SET $column=? WHERE ticker=? AND status IN $statuses")
        val updated=st.use{it.bindString(1,receipt.orderId);it.bindString(2,ticker);it.executeUpdateDelete()}
        if(updated!=1)log("RECEIPT_ROW_RECONCILE","ticker=$ticker exit=$exit order=${receipt.orderId} updated=$updated; receipt kept in worker, settlement reconciles")
        // Buy receipt records the order id only. Quantity/remaining are added
        // exactly once by patternOpen from the verified fill; setting them
        // here too double-counted every first-cycle buy (ledgerQty=4 vs
        // verifiedQty=2 at settlement). Crash before patternOpen: row stays
        // CLAIMED with buy_order set, recovery overwrites from exchange.
    }
    /** Legacy resting order recorded: row goes OPEN with the buy
     * order id, quantity/remaining left null (fills are not known
     * yet and may still arrive). Settlement reconciles the verified
     * aggregate quantity wholesale (patternFinishManaged RECONCILE_FLAT),
     * so no quantity is written here. */
    @Synchronized fun patternRestingRecorded(ticker:String,receipt:KalshiPhoneApi.PatternReceipt){
        val st=writableDatabase.compileStatement(
            "UPDATE pattern_orders SET status='OPEN',buy_order=? WHERE ticker=? AND status IN ('CLAIMED','OPEN') AND paid_micros=0")
        st.use{it.bindString(1,receipt.orderId);it.bindString(2,ticker)
            check(it.executeUpdateDelete()==1){"RESTING_ROW_MISMATCH ticker=$ticker order=${receipt.orderId}"}}
        log("LEAVE10_RESTING_RECORDED","market=$ticker order=${receipt.orderId} filled=${receipt.filled} remaining=${receipt.remaining}; legacy resting order, hold to settlement")
    }
    /** Resting maker order expired unfilled, proven by exchange review
     * (NO_FILL): release the OPEN row as NO_FILL. Only for a recorded
     * resting order with nothing paid/accounted. */
    @Synchronized fun patternRestingNoFill(ticker:String,orderId:String){
        val st=writableDatabase.compileStatement(
            "UPDATE pattern_orders SET status='NO_FILL' WHERE ticker=? AND buy_order=? AND status='OPEN' AND paid_micros=0 AND (quantity IS NULL OR quantity='0')")
        val updated=st.use{it.bindString(1,ticker);it.bindString(2,orderId);it.executeUpdateDelete()}
        if(updated==1)log("LEAVE10_RESTING_NO_FILL","market=$ticker order=$orderId resting order expired unfilled, exchange confirmed; no trade")
        else log("LEAVE10_RESTING_NO_FILL_BLOCKED","market=$ticker order=$orderId row not a resting unfilled order; left unresolved for exchange review")
    }
    @Synchronized fun pendingAccounting(reason:String){
        writableDatabase.execSQL("UPDATE state SET reason=? WHERE id=1 AND active=1 AND locked=0",arrayOf(reason.take(100)))
    }
    /** True when this exact order's fill was already accounted, proven by
     * the audit marker written in the same transaction as the aggregate
     * update. buy_order alone cannot prove it: the receipt records the
     * order id before the fill is accounted. */
    private fun alreadyAccounted(db:SQLiteDatabase,event:String,ticker:String,orderId:String):Boolean =
        db.rawQuery("SELECT 1 FROM audit WHERE name=? AND instr(message,?)=1 LIMIT 1",
            arrayOf(event,"market=$ticker order=$orderId ")).use{it.moveToFirst()}
    @Synchronized fun patternOpen(ticker:String,receipt:KalshiPhoneApi.PatternReceipt,fill:KalshiPhoneApi.PatternFill){
        require(fill.quantity.signum()>0 && fill.quantity.compareTo(receipt.filled)==0 &&
            fill.notionalMicros>=0 && fill.feeMicros>=0)
        val db=writableDatabase
        db.beginTransaction()
        try{
            // Idempotent: a retry after accounting succeeded but the caller
            // saw a failure must not add qty/paid/fees a second time.
            if(alreadyAccounted(db,"PATTERN_OPEN",ticker,receipt.orderId)){
                db.execSQL("UPDATE pattern_orders SET buy_order=? WHERE ticker=? AND status IN ('CLAIMED','OPEN','EXIT_PENDING')",
                    arrayOf(receipt.orderId,ticker))
                log("PATTERN_OPEN_DUPLICATE_IGNORED","market=$ticker order=${receipt.orderId} fill already accounted; aggregate unchanged")
                db.setTransactionSuccessful();return
            }
            val prior=db.rawQuery("SELECT quantity,remaining,paid_micros,fees_micros,status FROM pattern_orders WHERE ticker=? AND status IN ('CLAIMED','OPEN','EXIT_PENDING')",arrayOf(ticker)).use{
                check(it.moveToFirst()){"PATTERN_OPEN_ROW_MISSING ticker=$ticker"}
                listOf(it.getString(0),it.getString(1),it.getLong(2).toString(),it.getLong(3).toString(),it.getString(4))}
            val (totalQty,totalRem)=KalshiSettlementQty.afterBuy(
                prior[0]?.toBigDecimal(),prior[1]?.toBigDecimal(),fill.quantity)
            val st=db.compileStatement("""UPDATE pattern_orders SET status=?,buy_order=?,quantity=?,remaining=?,paid_micros=?,fees_micros=?
                WHERE ticker=? AND status IN ('CLAIMED','OPEN','EXIT_PENDING')""")
            st.use{
                it.bindString(1,KalshiLedgerRules.statusAfterBuyAccounting(prior[4]));it.bindString(2,receipt.orderId);it.bindString(3,totalQty.toPlainString())
                it.bindString(4,totalRem.toPlainString())
                it.bindLong(5,prior[2].toLong()+fill.notionalMicros)
                it.bindLong(6,prior[3].toLong()+fill.feeMicros);it.bindString(7,ticker)
                check(it.executeUpdateDelete()==1){"PATTERN_OPEN_ROW_CHANGED ticker=$ticker"}
            }
            log("PATTERN_OPEN","market=$ticker order=${receipt.orderId} quantity=${fill.quantity} avgPriceCents=${java.math.BigDecimal(fill.notionalMicros).movePointLeft(4).divide(fill.quantity,4,java.math.RoundingMode.HALF_UP)} paidDollars=${java.math.BigDecimal(fill.notionalMicros).movePointLeft(6)} feesDollars=${java.math.BigDecimal(fill.feeMicros).movePointLeft(6)}")
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    @Synchronized fun slowBulkNoFill(ticker:String){
        // Only an unsubmitted claim may be released. A recorded buy/exit
        // order means real exposure may exist; deleting the row would
        // orphan it and unblock new entries.
        val st=writableDatabase.compileStatement(
            "DELETE FROM pattern_orders WHERE ticker=? AND status='CLAIMED' AND paid_micros=0 AND buy_order IS NULL AND exit_order IS NULL")
        val deleted=st.use{it.bindString(1,ticker);it.executeUpdateDelete()}
        if(deleted==1)log("SLOWBULK_NO_FILL","market=$ticker claim released; fresh cross required")
        else log("SLOWBULK_NO_FILL_BLOCKED","market=$ticker claim not releasable (order recorded or already accounted); left unresolved for exchange review")
    }
    @Synchronized fun patternExitPending(ticker:String,reason:String){
        val st=writableDatabase.compileStatement("UPDATE pattern_orders SET status='EXIT_PENDING' WHERE ticker=? AND status IN ('CLAIMED','OPEN','EXIT_PENDING')")
        st.use{it.bindString(1,ticker)
            check(it.executeUpdateDelete()==1){"EXIT_PENDING_ROW_MISMATCH ticker=$ticker"}}
        log("PATTERN_EXIT_SENT","market=$ticker reason=$reason")
    }
    @Synchronized fun ledgerRemaining(ticker:String):java.math.BigDecimal? =
        readableDatabase.rawQuery("SELECT remaining FROM pattern_orders WHERE ticker=? AND status IN ('CLAIMED','OPEN','EXIT_PENDING')",arrayOf(ticker))
            .use{if(it.moveToFirst()&&!it.isNull(0))it.getString(0)?.toBigDecimal() else null}
    /** Only call after a proven pre-submit rejection. No exchange order exists for this attempt. */
    @Synchronized fun patternExitRejected(ticker:String,reason:String){
        val st=writableDatabase.compileStatement("UPDATE pattern_orders SET status='OPEN' WHERE ticker=? AND status='EXIT_PENDING'")
        val updated=st.use{it.bindString(1,ticker);it.executeUpdateDelete()}
        // Already OPEN is a harmless duplicate rejection handling; anything
        // else means the row moved on and must not be silently rewritten.
        if(updated==0){
            val status=readableDatabase.rawQuery("SELECT status FROM pattern_orders WHERE ticker=?",arrayOf(ticker))
                .use{if(it.moveToFirst())it.getString(0) else null}
            check(status=="OPEN"){"EXIT_REJECTED_ROW_MISMATCH ticker=$ticker status=$status"}
        }
        log("PATTERN_EXIT_RETRY","market=$ticker reason=$reason")
    }
    @Synchronized fun patternExitApplied(ticker:String,receipt:KalshiPhoneApi.PatternReceipt,fill:KalshiPhoneApi.PatternFill,remaining:java.math.BigDecimal){
        require(remaining.signum()>=0 && fill.quantity.signum()>=0 &&
            fill.quantity.compareTo(receipt.filled)==0 && fill.notionalMicros>=0 && fill.feeMicros>=0)
        val db=writableDatabase
        db.beginTransaction()
        try{
            if(alreadyAccounted(db,"PATTERN_EXIT_FILL",ticker,receipt.orderId)){
                log("PATTERN_EXIT_DUPLICATE_IGNORED","market=$ticker order=${receipt.orderId} fill already accounted; returned/fees unchanged")
                db.setTransactionSuccessful();return
            }
            val priorRemaining=db.rawQuery("SELECT remaining FROM pattern_orders WHERE ticker=? AND status='EXIT_PENDING'",arrayOf(ticker)).use{
                check(it.moveToFirst()){"EXIT_APPLIED_ROW_MISMATCH ticker=$ticker"}
                if(it.isNull(0))null else it.getString(0)?.toBigDecimal()}
            // Ledger remaining must agree with the caller's arithmetic;
            // a desynced in-memory remaining must not rewrite the journal.
            if(priorRemaining!=null){
                val expected=KalshiSettlementQty.afterSell(priorRemaining,fill.quantity)
                require(expected.compareTo(remaining)==0){
                    "EXIT_REMAINING_MISMATCH ticker=$ticker ledgerRemaining=$priorRemaining sold=${fill.quantity} callerRemaining=$remaining"}
            }
            val st=db.compileStatement("""UPDATE pattern_orders SET status='OPEN',exit_order=?,remaining=?,
                returned_micros=returned_micros+?,fees_micros=fees_micros+?
                WHERE ticker=? AND status='EXIT_PENDING'""")
            st.use{
                it.bindString(1,receipt.orderId);it.bindString(2,remaining.toPlainString())
                it.bindLong(3,fill.notionalMicros);it.bindLong(4,fill.feeMicros);it.bindString(5,ticker)
                check(it.executeUpdateDelete()==1){"EXIT_APPLIED_ROW_CHANGED ticker=$ticker"}
            }
            log("PATTERN_EXIT_FILL","market=$ticker order=${receipt.orderId} quantity=${fill.quantity} remaining=$remaining proceedsMicros=${fill.notionalMicros} feesMicros=${fill.feeMicros}")
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    @Synchronized fun patternFinishManaged(ticker:String,r:KalshiPhoneApi.RecoveredEntry):Long {
        require(r.ticker==ticker&&r.revenueMicros==r.saleMicros+r.settlementMicros &&
            r.fill.quantity.signum()>0 && r.fill.notionalMicros>=0 && r.fill.feeMicros>=0 &&
            r.revenueMicros>=0 && r.settledAt>0)
        val db=writableDatabase
        val pnl=KalshiLedgerRules.pnlCents(r.revenueMicros-r.fill.notionalMicros-r.fill.feeMicros)
        db.beginTransaction()
        try{
            var flatMismatch:String?=null
            db.rawQuery("SELECT buy_order,quantity,remaining FROM pattern_orders WHERE ticker=? AND rule_id=? AND status IN ('OPEN','EXIT_PENDING')",
                arrayOf(ticker,KalshiSlowBulkStrategy.RULE_ID.toString())).use{
                check(it.moveToFirst()){"SETTLEMENT_LEDGER_ROW_MISSING ticker=$ticker"}
                val ledgerQty=it.getString(1)?.toBigDecimal()?:java.math.BigDecimal.ZERO
                val remaining=if(it.isNull(2))null else it.getString(2)?.toBigDecimal()
                // Aggregate qty vs exchange total filled buy qty; buy_order is latest cycle.
                when(KalshiSettlementQty.settlementDecision(ledgerQty,r.fill.quantity,remaining)){
                    KalshiSettlementQty.SettlementDecision.MATCH->{}
                    KalshiSettlementQty.SettlementDecision.RECONCILE_FLAT->
                        flatMismatch="ticker=$ticker ledgerQty=$ledgerQty verifiedQty=${r.fill.quantity} remaining=${remaining?:0}; reconciling ledger to verified, flat, keep trading"
                    KalshiSettlementQty.SettlementDecision.ESCALATE->
                        check(false){"SETTLEMENT_LEDGER_QTY_MISMATCH ticker=$ticker ledgerQty=$ledgerQty verifiedQty=${r.fill.quantity} remaining=$remaining"}
                }
            }
            if(flatMismatch!=null)log("SETTLEMENT_QTY_MISMATCH_FLAT",flatMismatch!!)
            // Verified aggregate overwrites paid/fees/returned wholesale:
            // sell proceeds already in returned_micros are not added again.
            val st=db.compileStatement("""UPDATE pattern_orders SET status='SETTLED',quantity=?,remaining='0',paid_micros=?,fees_micros=?,
                returned_micros=?,settled=?,pnl_cents=? WHERE ticker=? AND rule_id=? AND status IN ('OPEN','EXIT_PENDING')""")
            st.use{
                it.bindString(1,r.fill.quantity.toPlainString());it.bindLong(2,r.fill.notionalMicros)
                it.bindLong(3,r.fill.feeMicros);it.bindLong(4,r.revenueMicros)
                it.bindLong(5,r.settledAt);it.bindLong(6,pnl);it.bindString(7,ticker)
                it.bindLong(8,KalshiSlowBulkStrategy.RULE_ID.toLong())
                check(it.executeUpdateDelete()==1){"SETTLEMENT_ROW_CHANGED ticker=$ticker"}
            }
            applyLivePnl(db,KalshiSlowBulkStrategy.RULE_ID,pnl,r.settledAt)
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
        log("PATTERN_SETTLED","market=$ticker pnlCents=$pnl saleMicros=${r.saleMicros} settlementMicros=${r.settlementMicros} reentryQuantity=${r.reentryQuantity}")
        return pnl
    }
    @Synchronized fun patternFinish(ticker:String,settlementMicros:Long,settledAt:Long=System.currentTimeMillis()):Long {
        require(settlementMicros>=0)
        val db=writableDatabase
        db.beginTransaction()
        var pnl=0L
        try {
            var ruleId=0
            db.rawQuery("SELECT paid_micros,fees_micros,returned_micros,rule_id FROM pattern_orders WHERE ticker=? AND status='OPEN'",arrayOf(ticker)).use{
                check(it.moveToFirst())
                ruleId=it.getInt(3)
                val net=it.getLong(2)+settlementMicros-it.getLong(0)-it.getLong(1)
                pnl=KalshiLedgerRules.pnlCents(net)
            }
            val st=db.compileStatement("""UPDATE pattern_orders SET status='SETTLED',remaining='0',returned_micros=returned_micros+?,settled=?,pnl_cents=?
                WHERE ticker=? AND status='OPEN'""")
            st.use{
                it.bindLong(1,settlementMicros);it.bindLong(2,settledAt);it.bindLong(3,pnl)
                it.bindString(4,ticker)
                check(it.executeUpdateDelete()==1){"SETTLEMENT_ROW_CHANGED ticker=$ticker"}
            }
            applyLivePnl(db,ruleId,pnl,settledAt)
            db.setTransactionSuccessful()
        } finally {db.endTransaction()}
        log("PATTERN_SETTLED","market=$ticker pnlCents=$pnl settlementMicros=$settlementMicros")
        return pnl
    }

    // ---- Market-net / daily-summary notification persistence ----
    // Dedupe + per-market nets live in the audit table (no schema change):
    // one MARKET_NET_CLAIMED row per settled market (written even when the
    // net is $0.00 and the notification is suppressed), one
    // DAILY_SUMMARY_CLAIMED row per ET day summarized.

    /** Exact aggregate net (micros) of a SETTLED market: returned (sale
     *  proceeds + settlement payout, all cycles) - paid - all fees. */
    @Synchronized fun marketNetMicros(ticker:String):Long? {
        readableDatabase.rawQuery(
            "SELECT returned_micros-paid_micros-fees_micros FROM pattern_orders WHERE ticker=? AND status='SETTLED'",
            arrayOf(ticker)).use{ if(it.moveToFirst())return it.getLong(0) }
        readableDatabase.rawQuery(
            "SELECT (COALESCE(returned_cents,0)-COALESCE(paid_cents,0)-COALESCE(fees_cents,0))*10000 FROM orders WHERE ticker=? AND status='SETTLED'",
            arrayOf(ticker)).use{ if(it.moveToFirst())return it.getLong(0) }
        return null
    }

    /** Claim the one per-market notification slot; false = already claimed
     *  (retry/recovery must not notify twice). Persists net + close time
     *  for the daily summary, surviving process death. */
    @Synchronized fun claimMarketNetNotification(ticker:String,netMicros:Long,closeMs:Long):Boolean {
        val already=readableDatabase.rawQuery(
            "SELECT 1 FROM audit WHERE name='MARKET_NET_CLAIMED' AND message LIKE ? LIMIT 1",
            arrayOf("market=$ticker %")).use{it.moveToFirst()}
        if(already)return false
        log("MARKET_NET_CLAIMED","market=$ticker netMicros=$netMicros closeMs=$closeMs")
        return true
    }

    /** All claimed per-market nets, for daily aggregation. */
    @Synchronized fun claimedMarketNets():List<KalshiMarketNetNotification.MarketNet> {
        val out=mutableListOf<KalshiMarketNetNotification.MarketNet>()
        readableDatabase.rawQuery(
            "SELECT message FROM audit WHERE name='MARKET_NET_CLAIMED' ORDER BY id",null).use{c->
            while(c.moveToNext()){
                val parts=c.getString(0).split(' ').associate{
                    it.substringBefore('=') to it.substringAfter('=',"") }
                val ticker=parts["market"]?:continue
                val net=parts["netMicros"]?.toLongOrNull()?:continue
                val close=parts["closeMs"]?.toLongOrNull()?:continue
                out.add(KalshiMarketNetNotification.MarketNet(ticker,close,net))
            }
        }
        return out
    }

    /** Settled markets with no notification claim yet (process died between
     *  settlement commit and claim, or settled before this feature). Used
     *  only to backfill the daily summary; closeMs falls back to the
     *  settlement timestamp. No per-market notification is sent for these. */
    @Synchronized fun unclaimedSettledMarkets():List<KalshiMarketNetNotification.MarketNet> {
        val claimed=claimedMarketNets().map{it.ticker}.toSet()
        val out=mutableListOf<KalshiMarketNetNotification.MarketNet>()
        readableDatabase.rawQuery(
            "SELECT ticker,returned_micros-paid_micros-fees_micros,settled FROM pattern_orders WHERE status='SETTLED'",null).use{c->
            while(c.moveToNext())if(c.getString(0) !in claimed)
                out.add(KalshiMarketNetNotification.MarketNet(c.getString(0),c.getLong(2),c.getLong(1)))
        }
        readableDatabase.rawQuery(
            "SELECT ticker,(COALESCE(returned_cents,0)-COALESCE(paid_cents,0)-COALESCE(fees_cents,0))*10000,settled FROM orders WHERE status='SETTLED'",null).use{c->
            while(c.moveToNext())if(c.getString(0) !in claimed)
                out.add(KalshiMarketNetNotification.MarketNet(c.getString(0),c.getLong(2),c.getLong(1)))
        }
        return out
    }

    /** Claim the one daily-summary slot for an ET day; false = already sent
     *  (or already decided suppressed) for that day. */
    @Synchronized fun claimDailySummary(day:String,detail:String):Boolean {
        val already=readableDatabase.rawQuery(
            "SELECT 1 FROM audit WHERE name='DAILY_SUMMARY_CLAIMED' AND message LIKE ? LIMIT 1",
            arrayOf("day=$day %")).use{it.moveToFirst()}
        if(already)return false
        log("DAILY_SUMMARY_CLAIMED","day=$day $detail")
        return true
    }

    data class Status(val active: Boolean, val locked: Boolean, val anchor: Long,
        val wager: Long, val equity: Long?, val cash: Long?, val updated: Long, val reason: String)

    @Synchronized fun status(): Status {
        readableDatabase.rawQuery(
            "SELECT active,locked,anchor,wager,equity,cash,updated,reason FROM state WHERE id=1", null
        ).use {
            check(it.moveToFirst())
            return Status(it.getInt(0)!=0, it.getInt(1)!=0, it.getLong(2), it.getLong(3),
                if(it.isNull(4)) null else it.getLong(4),
                if(it.isNull(5)) null else it.getLong(5),
                if(it.isNull(6)) 0L else it.getLong(6), it.getString(7))
        }
    }

    @Synchronized fun log(name: String, message: String) {
        val at=System.currentTimeMillis()
        writableDatabase.execSQL("INSERT INTO audit(at,name,message) VALUES (?,?,?)",
            arrayOf(at, name.take(80), message.take(3000)))
        // Trace is diagnostics only; its failure must never make a caller
        // retry (and double-apply) accounting that already committed.
        runCatching{liveTrace?.event(at,name,message.take(3000))}
    }

    /** Downloadable-file only (Andrew 2026-12-31): audit rows go
     *  to the CSV trace, never the written/on-screen log. */
    @Synchronized fun logFileOnly(name: String, message: String) {
        runCatching{liveTrace?.event(System.currentTimeMillis(),name,message.take(3000))}
    }

    @Synchronized fun updateFunds(funds: KalshiPhoneApi.Funds) {
        writableDatabase.execSQL("UPDATE state SET equity=?,cash=?,updated=? WHERE id=1",
            arrayOf(funds.equityCents,funds.cashCents,System.currentTimeMillis()))
    }

    /** A failed connection must never leave a recent balance looking valid. */
    @Synchronized fun connectionFailed(reason: String) {
        val safe = reason.take(100)
        // Always deactivate; preserve a lock's reason when locked.
        writableDatabase.execSQL(
            "UPDATE state SET active=0,reason=CASE WHEN locked=1 THEN reason ELSE ? END WHERE id=1",
            arrayOf(safe))
        log("CONNECTION_FAILED", safe)
    }

    @Synchronized fun connectionVerified(funds: KalshiPhoneApi.Funds) {
        updateFunds(funds)
        if (!status().active && !status().locked) {
            writableDatabase.execSQL(
                "UPDATE state SET reason='CONNECTED' WHERE id=1")
        }
        log("CONNECTED", "Verified real Kalshi equity through Vercel")
    }

    @Synchronized fun hasUncertainOrders(): Boolean {
        if(hasUnresolvedPattern()&&!restartResumableOnly())return true
        readableDatabase.rawQuery(
            "SELECT 1 FROM orders WHERE status='UNCERTAIN' LIMIT 1",null
        ).use { return it.moveToFirst() }
    }

    @Synchronized fun activate(funds: KalshiPhoneApi.Funds): String {
        val s=status()
        if (s.locked) return "LOCKED: review last force stop first"
        if (hasUncertainOrders()) {
            forceStop("UNKNOWN_ORDER: review Kalshi executions")
            return "UNKNOWN_ORDER: review before restarting"
        }
        updateFunds(funds)
        // No 50% drawdown lock: Andrew sizing is 50%/buy under
        // $3,000 (2026-12-30), so one settling loss halves the
        // balance by design and trading must continue compounding.
        val manual=liveBalance()
        if(manual<=0L)return "Set trading balance first"
        if(manual>funds.cashCents)return "Trading balance exceeds available cash"
        val anchor=if(s.anchor == 0L) funds.equityCents else s.anchor
        refreshDailyStake()
        val wager=dailyStake()
        writableDatabase.execSQL("""UPDATE state SET active=1,anchor=?,wager=?,reason='TRADING_ACTIVE',
            equity=?,cash=?,updated=? WHERE id=1""",arrayOf(anchor,wager,
                funds.equityCents,funds.cashCents,System.currentTimeMillis()))
        log("START", "Equity=${funds.equityCents}c stake=${wager}c anchor=${anchor}c")
        if(wager<KalshiSlowBulkStrategy.MIN_BUDGET_CENTS){
            val pct=selectedPercent()
            val fitPercent=KalshiSlowBulkStrategy.PERCENTS.firstOrNull{
                KalshiSlowBulkStrategy.stake(manual,it)>=KalshiSlowBulkStrategy.MIN_BUDGET_CENTS}
            val hint=if(fitPercent!=null)"raise percent to $fitPercent% (${KalshiSlowBulkStrategy.stake(manual,fitPercent)}c) or raise amount"
                else "raise amount to at least ${(KalshiSlowBulkStrategy.MIN_BUDGET_CENTS*100+pct-1)/pct}c at $pct%"
            log("STAKE_TOO_SMALL","selectedCents=$manual percent=$pct stakeCents=$wager minimumOrderCents=${KalshiSlowBulkStrategy.MIN_BUDGET_CENTS}; stake cannot afford 1 contract; NOT trading, monitoring only; $hint")
        }
        return "ACTIVE"
    }

    @Synchronized fun stop(reason: String = "USER_STOP") {
        writableDatabase.execSQL("UPDATE state SET active=0,reason=CASE WHEN locked=1 THEN reason ELSE ? END WHERE id=1",
            arrayOf(reason.take(100)))
        log("STOP",reason)
        if(reason=="USER_STOP")resetSessionSelectionIfFlat()
    }

    @Synchronized fun forceStop(reason: String) {
        writableDatabase.execSQL("UPDATE state SET active=0,locked=1,reason=? WHERE id=1",
            arrayOf(reason.take(100)))
        log("FORCE_STOP",reason)
    }

    @Synchronized fun resetAfterReview() {
        if(status().active) error("Stop trading before resetting")
        writableDatabase.execSQL("""UPDATE orders SET status='REVIEWED_UNCERTAIN'
            WHERE status='UNCERTAIN'""")
        writableDatabase.execSQL("UPDATE pattern_orders SET status='REVIEWED_UNCERTAIN' WHERE status IN ('CLAIMED','OPEN','EXIT_PENDING')")
        writableDatabase.execSQL("""UPDATE state SET anchor=0,wager=0,locked=0,
            active=0,reason='REVIEWED_RESET' WHERE id=1""")
        log("MANUAL_RESET","Reviewed lockout; old trade logs retained")
        // No stale balance/percent selection survives a manual reset;
        // the next START asks full/custom + percent fresh.
        resetSessionSelectionIfFlat()
    }

    @Synchronized fun checkRisk(funds: KalshiPhoneApi.Funds): Long? {
        updateFunds(funds)
        var s=status()
        if (!s.active || s.locked) return null
        if(s.anchor <= 0) { forceStop("INVALID_ANCHOR"); return null }
        // No drawdown lock (50% sizing by design, see activate()).
        // Roll the Eastern day: opening becomes the current session
        // balance and yesterday's cutoff latch clears. A position held
        // over midnight settles into the new day's net (applyLivePnl).
        refreshDailyStake()
        s=status()
        dailyCutoffReason()?.let{pendingAccounting(it);return null}
        val available=minOf(s.wager,funds.cashCents,liveBalance())
        if(available<KalshiSlowBulkStrategy.MIN_BUDGET_CENTS)return null
        return available
    }

    @Synchronized fun hasMarket(ticker: String): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM orders WHERE ticker=?", arrayOf(ticker)).use {
            return it.moveToFirst()
        }
    }

    /** Durable claim before placing order; a timeout never causes an automatic retry. */
    @Synchronized fun claim(ticker: String, outcome: String, count: Int,
                             clientId: String): Boolean {
        if (!status().active || hasMarket(ticker)) return false
        try {
            writableDatabase.execSQL("""INSERT INTO orders
                (ticker,outcome,client_id,count,status,created) VALUES (?,?,?,?,?,?)""",
                arrayOf(ticker,outcome,clientId,count,"UNCERTAIN",System.currentTimeMillis()))
            log("ORDER_SENT","ticker=$ticker outcome=$outcome contracts=$count id=$clientId max=69c")
            return true
        } catch(_: Exception) { return false }
    }

    @Synchronized fun acknowledge(ticker: String, orderId: String) {
        val st=writableDatabase.compileStatement(
            "UPDATE orders SET order_id=?,status='PENDING_SETTLEMENT' WHERE ticker=? AND status='UNCERTAIN'")
        val updated=st.use{it.bindString(1,orderId);it.bindString(2,ticker);it.executeUpdateDelete()}
        if(updated==1)log("ORDER_RESPONSE","ticker=$ticker order_id=$orderId")
        else log("ORDER_RESPONSE_IGNORED","ticker=$ticker order_id=$orderId row not UNCERTAIN; left unchanged")
    }

    @Synchronized fun pending(): List<Triple<String,String,String>> {
        val rows=mutableListOf<Triple<String,String,String>>()
        readableDatabase.rawQuery(
            "SELECT ticker,outcome,order_id FROM orders WHERE status='PENDING_SETTLEMENT'",null
        ).use { while(it.moveToNext()) rows.add(Triple(it.getString(0),it.getString(1),it.getString(2))) }
        return rows
    }

    @Synchronized fun rejected(ticker: String, reason: String) {
        writableDatabase.execSQL("UPDATE orders SET status='REJECTED' WHERE ticker=? AND status='UNCERTAIN'",arrayOf(ticker))
        log("ORDER_REJECTED","market=$ticker code=$reason")
    }

    @Synchronized fun noFill(ticker: String) {
        // Guarded: an unguarded update could rewrite a SETTLED row.
        val st=writableDatabase.compileStatement(
            "UPDATE orders SET status='NO_FILL' WHERE ticker=? AND status='UNCERTAIN'")
        val updated=st.use{it.bindString(1,ticker);it.executeUpdateDelete()}
        if(updated==1)log("NO_FILL","market=$ticker")
        else log("NO_FILL_IGNORED","market=$ticker row not UNCERTAIN; left unchanged")
    }

    @Synchronized fun settle(ticker: String, paid: Long, fee: Long, returned: Long): Long {
        val pnl=returned-paid-fee
        val time=System.currentTimeMillis()
        val st=writableDatabase.compileStatement("""UPDATE orders SET status='SETTLED',settled=?,
            paid_cents=?,fees_cents=?,returned_cents=?,pnl_cents=? WHERE ticker=?
            AND status='PENDING_SETTLEMENT'""")
        val updated=st.use{
            it.bindLong(1,time);it.bindLong(2,paid);it.bindLong(3,fee)
            it.bindLong(4,returned);it.bindLong(5,pnl);it.bindString(6,ticker)
            it.executeUpdateDelete()}
        if(updated==0){
            // Duplicate settle: report the stored result, never re-log a
            // second settlement the caller could apply twice.
            val stored=readableDatabase.rawQuery(
                "SELECT pnl_cents FROM orders WHERE ticker=? AND status='SETTLED'",arrayOf(ticker))
                .use{if(it.moveToFirst()&&!it.isNull(0))it.getLong(0) else null}
            log("SETTLE_DUPLICATE_IGNORED","ticker=$ticker storedPnlCents=$stored")
            return stored?:0L
        }
        log("SETTLED","ticker=$ticker cost=${paid}c fees=${fee}c returned=${returned}c pnl=${pnl}c")
        return pnl
    }

    data class Today(val wins: Int, val losses: Int, val profit: Long, val loss: Long) {
        val net: Long get() = profit-loss
    }
    /** Daily counters reset at actual ET midnight by the phone clock
     * (Andrew 2026-12-20: keep the reset, fix it firing at 23:59 phone
     * time because the server clock runs ~55s ahead of the phone). */
    @Synchronized fun today(): Today {
        val date=java.time.Instant.now().atZone(zone).toLocalDate()
        val from=date.atStartOfDay(zone).toInstant().toEpochMilli()
        val to=date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        var w=0;var l=0;var pos=0L;var neg=0L
        readableDatabase.rawQuery(
            """SELECT pnl_cents FROM orders WHERE status='SETTLED' AND settled>=? AND settled<?
               UNION ALL SELECT pnl_cents FROM pattern_orders WHERE status='SETTLED' AND settled>=? AND settled<?""",
            arrayOf(from.toString(),to.toString(),from.toString(),to.toString())
        ).use {
            while(it.moveToNext()) {
                if(it.isNull(0))continue
                val cents=it.getLong(0)
                if(cents>0) {w++;pos+=cents}
                if(cents<0) {l++;neg-=cents}
            }
        }
        return Today(w,l,pos,neg)
    }

    private fun csv(value: String): String =
        "\"" + value.replace("\"", "\"\"").replace("\n", " ") + "\""

    /** Export every trade and audit event, including failed and uncertain orders. */
    @Synchronized fun exportCsv(): String {
        val out = StringBuilder("type,time_utc,ticker,outcome,client_id,order_id,count,status,paid_cents,fee_cents,returned_cents,pnl_cents,event,message\n")
        readableDatabase.rawQuery("""SELECT ticker,outcome,client_id,order_id,count,status,
            created,settled,paid_cents,fees_cents,returned_cents,pnl_cents
            FROM orders ORDER BY created ASC""",null).use { rows ->
            while(rows.moveToNext()) {
                val fields=listOf("ORDER",
                    Instant.ofEpochMilli(rows.getLong(6)).toString(),
                    rows.getString(0),rows.getString(1),rows.getString(2),
                    if(rows.isNull(3)) "" else rows.getString(3),
                    rows.getInt(4).toString(),rows.getString(5),
                    if(rows.isNull(8)) "" else rows.getLong(8).toString(),
                    if(rows.isNull(9)) "" else rows.getLong(9).toString(),
                    if(rows.isNull(10)) "" else rows.getLong(10).toString(),
                    if(rows.isNull(11)) "" else rows.getLong(11).toString(),"","")
                out.append(fields.joinToString(",") { csv(it) }).append('\n')
            }
        }
        // Aggregate pattern/slow-bulk rows were missing from the export:
        // per-market paid/fees/returned existed only inside audit text.
        // Money columns are exact decimal cents (micros / 10000).
        readableDatabase.rawQuery("""SELECT ticker,outcome,rule_id,status,created,settled,
            buy_order,exit_order,quantity,remaining,paid_micros,fees_micros,returned_micros,pnl_cents
            FROM pattern_orders ORDER BY created ASC""",null).use { rows ->
            fun cents(micros:Long)=java.math.BigDecimal(micros).movePointLeft(4).toPlainString()
            while(rows.moveToNext()) {
                val fields=listOf("PATTERN",
                    Instant.ofEpochMilli(rows.getLong(4)).toString(),
                    rows.getString(0),rows.getString(1),"",
                    if(rows.isNull(6)) "" else rows.getString(6),
                    if(rows.isNull(8)) "" else rows.getString(8),
                    rows.getString(3),
                    cents(rows.getLong(10)),cents(rows.getLong(11)),cents(rows.getLong(12)),
                    if(rows.isNull(13)) "" else rows.getLong(13).toString(),
                    "rule=${rows.getInt(2)}",
                    "settled="+(if(rows.isNull(5)) "" else Instant.ofEpochMilli(rows.getLong(5)).toString())+
                        " exitOrder="+(if(rows.isNull(7)) "" else rows.getString(7))+
                        " remaining="+(if(rows.isNull(9)) "" else rows.getString(9)))
                out.append(fields.joinToString(",") { csv(it) }).append('\n')
            }
        }
        readableDatabase.rawQuery(
            "SELECT at,name,message FROM audit ORDER BY id ASC",null
        ).use { rows ->
            while(rows.moveToNext()) {
                val fields=listOf("EVENT",Instant.ofEpochMilli(rows.getLong(0)).toString())+
                    List(10){""}+listOf(rows.getString(1),rows.getString(2))
                out.append(fields.joinToString(",") { csv(it) }).append('\n')
            }
        }
        return out.toString()
    }

    @Synchronized fun recentEvents(all:Boolean=false): String {
        val result=mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT at,name,message FROM audit WHERE name!='MARKET_AUDIT_ROW' ORDER BY id DESC"+if(all)" LIMIT 5000" else " LIMIT 120",null
        ).use {
            while (it.moveToNext()) {
                val local=Instant.ofEpochMilli(it.getLong(0)).atZone(zone).toLocalDateTime().withNano(0)
                result.add("$local  ${it.getString(1)}  ${it.getString(2)}")
            }
        }
        return result.joinToString("\n").ifEmpty { "No trades or events yet." }
    }
}
