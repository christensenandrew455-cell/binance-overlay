package com.decisionoverlay.checker

import android.content.Context
import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Pure helpers for API error/rate-limit/session decisions (unit-tested). */
internal object KalshiApiErrors {
    /** A 429 seals the cooldown; so does an upstream-429 wrapped in a
     * 502/503 by the bridge — otherwise the phone retries straight into
     * the exchange rate limit it was just told about. */
    fun isRateLimited(status:Int, remoteError:String?):Boolean =
        status==429 || remoteError?.contains("RATE_LIMITED")==true ||
            remoteError?.contains("UPSTREAM_HTTP_429")==true
    /** Stream failure/end-reason strings that mean the exchange (or the
     * bridge relaying it) rate-limited us: STREAM_HTTP_429_..., BRTI_HTTP_429,
     * HTTP_429_..., *_RATE_LIMITED. Stream readers seal the shared cooldown
     * on these; the worker waits the full 60s before reconnecting. */
    fun isRateLimitedMessage(message:String?):Boolean =
        message!=null && ("429" in message || "RATE_LIMITED" in message)
    /** Retry-After is either delta-seconds or an HTTP-date. Returns ms to
     * wait from [nowMs], clamped to [0, 1h]; null if unparseable. */
    fun retryAfterMs(header:String?, nowMs:Long):Long? {
        val value=header?.trim()?.takeIf{it.isNotEmpty()} ?: return null
        value.toLongOrNull()?.let { return it.coerceIn(0L,3600L)*1000L }
        val at=runCatching {
            java.time.ZonedDateTime.parse(value,
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli()
        }.getOrNull() ?: return null
        return (at-nowMs).coerceIn(0L,3600_000L)
    }
    /** Specific, log-safe error code from an exception message: keeps the
     * HTTP code plus sanitized reason/detail suffix, drops anything else
     * (HTML, headers, secrets) to a generic code. */
    fun safeCode(message:String?, fallback:String="AUTH_OR_BALANCE_FAILED"):String {
        val text=message.orEmpty()
        if(Regex("^HTTP_[0-9]{3}_[A-Z0-9_]{1,120}( (reason|detail)=[A-Za-z0-9_.:=-]{1,120}){0,2}$").matches(text))
            return text
        if(text in setOf("TRADING_PASSWORD_REQUIRED","TRADING_SESSION_INVALID",
                "TRADING_SESSION_EXPIRED","TRADING_SESSION_CLEARED",
                "SERVER_CLOCK_SYNC_UNAVAILABLE","VERCEL_SERVER_UPDATE_PENDING",
                "HTTP_429_KALSHI_RATE_LIMITED")) return text
        return fallback
    }
    /** Server sessions last 8h; accept only a plausible expiry window so a
     * broken/absurd expiresAt cannot silently extend authorization. */
    fun sessionExpiryValid(expiresAt:Long, nowMs:Long):Boolean =
        expiresAt>nowMs && expiresAt-nowMs<=8L*3600_000L+600_000L
}

/** Generation gate: clearing the session (STOP/cancel) invalidates an
 * authorize call still in flight, so its token is discarded on return
 * instead of being installed after the user already stopped. */
internal class KalshiSessionGate {
    @Volatile private var generation=0
    fun capture():Int=generation
    fun invalidate(){generation++}
    fun isCurrent(captured:Int):Boolean=captured==generation
}

/** Client identity sent on EVERY API payload (REST + streams) so the
 * server can version-gate: a phone build/strategy the server does not
 * recognise must be rejected, never traded on mismatched rules. */
internal const val CLIENT_VERSION = "1.4.0" // keep in sync with versionName
internal fun stampClientVersion(payload:JSONObject,clientBuild:Long):JSONObject =
    payload.put("strategyVersion",KalshiSlowBulkStrategy.VERSION)
        .put("clientVersion",CLIENT_VERSION)
        .put("clientBuild",clientBuild)

/** The Kalshi private key remains in Vercel; the phone sends no Kalshi credentials. */

/** Parse public market quote in cents. Dollars fields preferred, legacy
 * integer-cent fields as fallback; a locked book (bid==ask) is a valid
 * quote, not a failure (Quote allows bid<=ask). Null = unusable. */
internal fun parsePublicQuote(m:org.json.JSONObject):Pair<BigDecimal,BigDecimal>?{
    fun dollars(k:String)=m.optString(k).takeIf{it.isNotBlank()}
        ?.let{runCatching{BigDecimal(it).movePointRight(2)}.getOrNull()}
    fun cents(k:String)=if(m.has(k)&&!m.isNull(k))
        runCatching{BigDecimal(m.get(k).toString())}.getOrNull() else null
    val bid=dollars("yes_bid_dollars")?:cents("yes_bid")?:return null
    val ask=dollars("yes_ask_dollars")?:cents("yes_ask")?:return null
    return if(bid.signum()<0||ask<bid||ask>BigDecimal(100))null else bid to ask
}

internal fun parsePatternReceipt(j:JSONObject):KalshiPhoneApi.PatternReceipt {
    val r=j.getJSONObject("receipt")
    val id=r.getString("orderId")
    val qty=r.getString("filled").toBigDecimal()
    // Resting maker receipt: remaining (or remaining_count) >0 is
    // a live unfilled quantity, not an error. Absent = done order.
    val remaining=(r.optString("remaining").takeIf{it.isNotBlank()&&it!="null"}
        ?:r.optString("remaining_count").takeIf{it.isNotBlank()&&it!="null"})
        ?.toBigDecimalOrNull()?:BigDecimal.ZERO
    require(id.isNotBlank() && qty>=BigDecimal.ZERO && qty<=BigDecimal(1000) &&
        remaining>=BigDecimal.ZERO && remaining<=BigDecimal(1000) &&
        qty+remaining<=BigDecimal(1000))
    val token=j.getString("token")
    require(token.length in 40..8192)
    val requested=r.optString("requested").toBigDecimalOrNull()
    require(requested==null || (requested>=qty && requested<=BigDecimal(1000)))
    fun optionalLong(key:String)=j.optLong(key,-1L).takeIf{it>=0}
    return KalshiPhoneApi.PatternReceipt(id,qty,token,requested,optionalLong("budgetCents"),
        optionalLong("equityCents"),optionalLong("cashCents"),optionalLong("exchangeCashCents"),
        j.optInt("limitUnits",-1).takeIf{it in 1..9999},remaining)
}

internal class KalshiPhoneApi(private val context: Context) {
    companion object {
        private const val API_URL = "https://binance-overlay-brown.vercel.app/api/kalshi"
        @Volatile private var activeSession: String? = null
        @Volatile private var activeSessionExpiresAt:Long = 0L
        private val sessionGate = KalshiSessionGate()
        // Shared by dashboard and service instances within this app process.
        private val requestLock = Any()
        private const val REQUEST_GAP_MS = 1000L
        private const val LIVE_QUOTE_INTERVAL_MS = 250L
        private const val RATE_LIMIT_BACKOFF_MS = 15_000L // bucket refills ~1/s; 60s froze sell-arm install live
        private var nextRequestAt = 0L
        @Volatile private var cooldownUntil = 0L
        fun inRateLimitCooldown(): Boolean = SystemClock.elapsedRealtime() < cooldownUntil
        /** Seal the shared cooldown. Stream readers (pattern/BRTI/quote)
         * must call this on a 429 frame/response so REST and urgent order
         * paths pause too, not just the stream that saw it. */
        internal fun noteRateLimited(retryAfterHeader:String?=null) {
            val wait=maxOf(RATE_LIMIT_BACKOFF_MS,
                KalshiApiErrors.retryAfterMs(retryAfterHeader,System.currentTimeMillis()) ?: 0L)
            cooldownUntil=maxOf(cooldownUntil,SystemClock.elapsedRealtime()+wait)
        }
    }
    /** versionCode of this install (CI run number; 1052 was the last
     * old-strategy build). 0 if unreadable; strategyVersion still gates. */
    private val clientBuild:Long by lazy {
        runCatching {
            val info=context.packageManager.getPackageInfo(context.packageName,0)
            if(android.os.Build.VERSION.SDK_INT>=28)info.longVersionCode
            else info.versionCode.toLong() // pre-28 fallback, deprecated but correct
        }.getOrDefault(0L)
    }
    // No OkHttp-internal retries: a retry after STOP (or after a 429) must
    // never leave the phone. App-level retries re-check stopped/cooldown.
    private val http = OkHttpClient.Builder()
        .connectTimeout(5,TimeUnit.SECONDS)
        .writeTimeout(10,TimeUnit.SECONDS)
        .readTimeout(12,TimeUnit.SECONDS)
        .callTimeout(18,TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build()

    private fun call(payload: JSONObject): JSONObject = synchronized(requestLock) {
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        val waitMs = nextRequestAt-SystemClock.elapsedRealtime()
        if(waitMs>0) SystemClock.sleep(waitMs)
        // Live reads are start-to-start paced; other requests retain their existing gap.
        val liveQuote=payload.optString("action") in setOf("pattern_live_samples","pattern_exit_sample")
        val started=SystemClock.elapsedRealtime()
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        try {
            callSerial(payload)
        } finally {
            nextRequestAt=if(liveQuote)maxOf(started+LIVE_QUOTE_INTERVAL_MS,SystemClock.elapsedRealtime())
                else SystemClock.elapsedRealtime()+REQUEST_GAP_MS
        }
    }

    /** Public unauthenticated market quote direct from Kalshi (no Vercel
     * function time). Phone-watch mode polls this while the server stream
     * is off; returns yesBid/yesAsk in cents, or null on any failure. */
    /** Result carries the failure reason: a silent null hid a dead
     * phone-watch poll for 13 minutes live 2026-12-18 (no HIT20, no
     * quotes in recorder, generic no-quotes alert, no cause logged). */
    data class PublicQuote(val bidAsk:Pair<BigDecimal,BigDecimal>?,val error:String?)
    fun publicQuote(ticker:String):PublicQuote{
        return try{
            val req=Request.Builder()
                .url("https://external-api.kalshi.com/trade-api/v2/markets/$ticker")
                .header("Accept","application/json").build()
            http.newBuilder().readTimeout(3,TimeUnit.SECONDS).callTimeout(4,TimeUnit.SECONDS)
                .build().newCall(req).execute().use{resp->
                    if(!resp.isSuccessful)return PublicQuote(null,"HTTP_${resp.code}")
                    val m=JSONObject(resp.body?.string()?:"").optJSONObject("market")
                        ?:return PublicQuote(null,"NO_MARKET_OBJECT")
                    val q=parsePublicQuote(m)?:return PublicQuote(null,"BAD_QUOTE_FIELDS")
                    PublicQuote(q,null)
                }
        }catch(e:Exception){PublicQuote(null,e.javaClass.simpleName+":"+(e.message?:"").take(80))}
    }
    // Orders bypass the ordinary polling lock, never the exchange rate-limit cooldown.
    private val orderHttp = http.newBuilder().retryOnConnectionFailure(false).build()
    private fun callSerial(payload: JSONObject, urgent: Boolean = false): JSONObject {
        // Cooldown pauses ALL API calls, urgent order paths included; a 429
        // must not be answered by immediately hammering the API again.
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        stampClientVersion(payload,clientBuild)
        val raw=payload.toString()
        val builder=Request.Builder().url(API_URL)
            .header("Accept","application/json")
            .post(raw.toRequestBody("text/plain; charset=utf-8".toMediaType()))
        // balance is authenticated server-side: equity/cash must never be
        // readable by anyone who merely knows the API URL.
        if(payload.optString("action") in setOf("balance","order","fills","prepare_order","refresh_session") || payload.optString("action").startsWith("pattern_")) {
            val session=activeSession ?: error("TRADING_PASSWORD_REQUIRED")
            builder.header("Authorization","Bearer $session")
        }
        val request=builder.build()
        val clockStarted=SystemClock.elapsedRealtime()
        return (if(urgent) orderHttp else http).newCall(request).execute().use { res ->
            val text=res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                val remote=runCatching {JSONObject(text)}.getOrNull()
                val remoteError=remote?.optString("error")
                if(KalshiApiErrors.isRateLimited(res.code,remoteError))
                    noteRateLimited(res.header("Retry-After"))
                // Never put remote HTML, request headers or secret values into local logs.
                // Server reason/detail fields are fixed-category codes; log them
                // (sanitized) so a rejection is diagnosable from phone logs alone.
                val code=remoteError?.takeIf { Regex("^[A-Z0-9_]{1,120}$").matches(it) }
                    ?: "NON_JSON_RESPONSE"
                val detail=listOf("reason","detail").mapNotNull { key->
                    remote?.optString(key)?.takeIf { Regex("^[A-Za-z0-9_.:=-]{1,120}$").matches(it) }
                        ?.let { "$key=$it" }
                }.joinToString(" ")
                error("HTTP_${res.code}_$code"+if(detail.isEmpty())"" else " $detail")
            }
            val result=runCatching {JSONObject(text)}
                .getOrElse {error("SERVER_JSON_INVALID_${res.code}")}
            // Resync the server clock from any response that carries it:
            // the phone clock can be ~55s behind, and a long session must
            // not ride on one anchor taken at START.
            val serverMs=result.optLong("serverTimeMs",0L)
            if(serverMs>0L)
                KalshiServerClock.update(serverMs,clockStarted,SystemClock.elapsedRealtime())
            result
        }
    }
    fun quoteStream(ticker:String):KalshiQuoteStream {
        require(Regex("^KXBTC15M-[A-Za-z0-9-]+$").matches(ticker))
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        val token=activeSession ?: error("TRADING_PASSWORD_REQUIRED")
        // Separate long-lived response from serialized REST account requests.
        val request=Request.Builder().url(API_URL)
            .header("Accept","application/x-ndjson")
            .header("Authorization","Bearer $token")
            .post(stampClientVersion(JSONObject().put("action","stream").put("ticker",ticker),clientBuild)
                .toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        val client=http.newBuilder().readTimeout(25,TimeUnit.SECONDS)
            .callTimeout(0,TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
        return KalshiQuoteStream(ticker,client.newCall(request))
    }
    fun brtiCall():okhttp3.Call {
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        val token=activeSession?:error("TRADING_PASSWORD_REQUIRED")
        val request=Request.Builder().url(API_URL)
            .header("Accept","application/x-ndjson")
            .header("Authorization","Bearer $token")
            .post(stampClientVersion(JSONObject().put("action","pattern_brti_stream"),clientBuild).toString().toRequestBody("text/plain; charset=utf-8".toMediaType())).build()
        return http.newBuilder().readTimeout(20,TimeUnit.SECONDS).callTimeout(0,TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false).build().newCall(request)
    }
    fun patternLiveStream(markets:List<PatternMarket>,fastArm:JSONObject?=null,sellArm:JSONObject?=null,autonomous:Boolean=false,onFastEvent:(JSONObject)->Unit={},onDiagnostic:(String)->Unit={},onFrame:(KalshiPatternStream.Frame,Long)->Unit={_,_->},onHeartbeat:()->Unit={}):KalshiPatternStream {
        require(markets.isNotEmpty()&&markets.size<=4&&markets.all{KalshiPatternCatalog.coinFor(it.ticker)=="BTC"})
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        val token=activeSession?:error("TRADING_PASSWORD_REQUIRED")
        val body=stampClientVersion(JSONObject().put("action","pattern_live_stream").put("adaptive",true)
            .put("linesChecksum",KalshiSlowBulkLines.CHECKSUM_SHA256)
            .put("markets",JSONArray(markets.map{it.proof})),clientBuild)
        if(fastArm!=null)body.put("fastArm",fastArm) // server-side buy trigger in-stream
        if(sellArm!=null)body.put("sellArm",sellArm) // server-side sell trigger in-stream
        // Autonomous (takeover/holding): server keeps trading this
        // market if the phone disconnects (wifi), chains at rotation.
        if(autonomous)body.put("autonomous",true)
        val request=Request.Builder().url(API_URL)
            .header("Accept","application/x-ndjson")
            .header("Authorization","Bearer $token")
            .post(body.toString().toRequestBody("text/plain; charset=utf-8".toMediaType())).build()
        val client=http.newBuilder().readTimeout(25,TimeUnit.SECONDS)
            .callTimeout(0,TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
        return KalshiPatternStream(markets,client.newCall(request),onFrame,onFastEvent,onDiagnostic,onHeartbeat)
    }
    data class Funds(val equityCents:Long,val cashCents:Long) {
        val dollars:String get()=BigDecimal(equityCents).movePointLeft(2).toPlainString()
    }
    /** A new password is required for every press of START. Never save it.
     * If STOP/cancel clears the session while this call is in flight, the
     * returned token is discarded, never installed. */
    fun authorizeStart(password: String) {
        clearSession()
        val captured=sessionGate.capture()
        val j=call(JSONObject().put("action","start_session").put("password",password))
        if(!sessionGate.isCurrent(captured)) error("TRADING_SESSION_CLEARED")
        val token=j.getString("sessionToken")
        require(token.length in 60..2048) {"TRADING_SESSION_INVALID"}
        val expires=j.getLong("expiresAt")
        val now=KalshiServerClock.nowMs()
        if(expires<=now) error("TRADING_SESSION_EXPIRED")
        require(KalshiApiErrors.sessionExpiryValid(expires,now)){"TRADING_SESSION_INVALID"}
        if(!sessionGate.isCurrent(captured)) error("TRADING_SESSION_CLEARED")
        activeSessionExpiresAt=expires
        activeSession=token
    }
    /** Auto-refresh before the 8h expiry while trading stays active.
     * Server caps the chain at 7 days from the password START, then
     * this fails and the worker stops for re-authorization as before.
     * Returns true only when a fresh token was installed; a STOP
     * (clearSession) during the call discards the returned token. */
    fun refreshSessionIfNeeded(now:Long=KalshiServerClock.nowMs()):Boolean {
        val current=activeSession ?: return false
        if(activeSessionExpiresAt-now>2L*3600_000L) return false
        val captured=sessionGate.capture()
        val j=call(JSONObject().put("action","refresh_session"))
        if(!sessionGate.isCurrent(captured)||activeSession!=current)
            error("TRADING_SESSION_CLEARED")
        val token=j.getString("sessionToken")
        require(token.length in 60..2048) {"TRADING_SESSION_INVALID"}
        val expires=j.getLong("expiresAt")
        val at=KalshiServerClock.nowMs()
        if(expires<=at) error("TRADING_SESSION_EXPIRED")
        require(KalshiApiErrors.sessionExpiryValid(expires,at)){"TRADING_SESSION_INVALID"}
        if(!sessionGate.isCurrent(captured)||activeSession!=current)
            error("TRADING_SESSION_CLEARED")
        activeSessionExpiresAt=expires
        activeSession=token
        return true
    }
    fun sessionExpiresAt():Long=activeSessionExpiresAt
    fun appContext():Context=context
    /** STOP signal to the server (build 1048): autonomous arms survive
     * a dropped connection, so STOP must say so explicitly. Best
     * effort on its own thread with the captured token; never blocks
     * STOP, never retries. */
    fun disarmServerAsync() {
        val token=activeSession?:return
        Thread({
            runCatching{
                val req=Request.Builder().url(API_URL)
                    .header("Accept","application/json")
                    .header("Authorization","Bearer $token")
                    .post(stampClientVersion(JSONObject().put("action","pattern_disarm"),clientBuild).toString()
                        .toRequestBody("text/plain; charset=utf-8".toMediaType())).build()
                http.newBuilder().connectTimeout(2,TimeUnit.SECONDS)
                    .readTimeout(2,TimeUnit.SECONDS).callTimeout(3,TimeUnit.SECONDS)
                    .retryOnConnectionFailure(false).build()
                    .newCall(req).execute().use{it.body?.string()}
            }
        },"kalshi-disarm").apply{isDaemon=true}.start()
    }
    fun clearSession() {
        KalshiNetworkFallback.release(context)
        sessionGate.invalidate()
        activeSession=null;activeSessionExpiresAt=0L
    }
    // Never knowingly open a fresh position close to authorization expiry.
    fun canOpenNewPosition(now:Long=KalshiServerClock.nowMs()) =
        hasSession()&&activeSessionExpiresAt-now>20*60_000L
    /** An expired session is no session (server clock, not phone clock). */
    fun hasSession(): Boolean =
        !activeSession.isNullOrBlank()&&activeSessionExpiresAt>KalshiServerClock.nowMs()

    fun tradingEnabled():Boolean {
        val result=call(JSONObject().put("action","capabilities"))
        if(result.optString("scheduleVersion")!="original-hours-v1") error("VERCEL_SERVER_UPDATE_PENDING")
        return result.optBoolean("tradingEnabled",false)
    }
    fun balance():Funds {
        if(!hasSession()) error("TRADING_PASSWORD_REQUIRED")
        val j=call(JSONObject().put("action","balance"))
        val equity=j.getLong("equityCents")
        val cash=j.getLong("cashCents")
        require(equity>=0&&cash>=0&&cash<=equity){"Invalid Kalshi balance"}
        return Funds(equity,cash)
    }
    data class Market(val ticker:String,val closeTime:Instant,val status:String)
    fun currentMarket(now:Instant):Market? {
        val j=call(JSONObject().put("action","current_market"))
        val m=j.optJSONObject("market") ?: return null
        val ticker=m.getString("ticker")
        val close=Instant.parse(m.getString("close_time"))
        if(!ticker.startsWith("KXBTC15M-")||now.isBefore(close.minusSeconds(900))||
            !now.isBefore(close))return null
        return Market(ticker,close,m.optString("status"))
    }
    fun market(ticker:String):JSONObject {
        require(Regex("^KXBTC15M-[A-Za-z0-9-]+$").matches(ticker))
        return call(JSONObject().put("action","market").put("ticker",ticker))
            .getJSONObject("market")
    }
    fun ask(ticker:String,outcome:String):BigDecimal? {
        require(outcome=="YES"||outcome=="NO")
        val j=call(JSONObject().put("action","ask").put("ticker",ticker)
            .put("outcome",outcome))
        if(j.isNull("ask"))return null
        return BigDecimal(j.getString("ask"))
    }
    data class Asks(val yes:BigDecimal?,val no:BigDecimal?)
    fun asks(ticker:String):Asks {
        val j=call(JSONObject().put("action","asks").put("ticker",ticker))
        fun price(key:String):BigDecimal? =
            if(j.isNull(key)) null else BigDecimal(j.getString(key))
        return Asks(price("yes"),price("no"))
    }
    data class Prepared(val ticker:String,val funds:Funds,val maxCount:Int,val permit:String,val expiresAt:Long,val exchangeIndex:Int,val exchangeCashCents:Long)
    fun prepare(ticker:String):Prepared {
        val j=call(JSONObject().put("action","prepare_order").put("ticker",ticker))
        val funds=Funds(j.getLong("equityCents"),j.getLong("cashCents"))
        require(funds.cashCents>=0 && funds.equityCents>=funds.cashCents)
        val count=j.getInt("maxCount")
        val permit=j.getString("permit")
        require(count in 0..1000 && permit.length in 40..2048)
        val exchangeIndex=j.getInt("exchangeIndex")
        val exchangeCash=j.getLong("exchangeCashCents")
        require(exchangeIndex>=0 && exchangeCash>=0 && count*79L<=exchangeCash) {"INVALID_EXCHANGE_BUDGET"}
        return Prepared(ticker,funds,count,permit,j.getLong("expiresAt"),exchangeIndex,exchangeCash)
    }
    data class Submitted(val clientId:String,val orderId:String?,val fillCount:BigDecimal?,val remainingCount:BigDecimal?,val timing:JSONObject?)
    fun submit(ticker:String,outcome:String,count:Int,clientId:String,permit:String):Submitted {
        require(outcome=="YES"||outcome=="NO")
        require(ticker.startsWith("KXBTC15M-")&&count in 1..1000)
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        val result=callSerial(JSONObject().put("action","order").put("ticker",ticker)
            .put("outcome",outcome).put("count",count).put("permit",permit),urgent=true)
        return Submitted(
            result.optString("clientId"),
            result.optString("orderId").takeIf { it.isNotBlank() && it!="null" },
            result.optString("fillCount").toBigDecimalOrNull(),
            result.optString("remainingCount").toBigDecimalOrNull(),
            result.optJSONObject("timing")
        )
    }
    fun fills(orderId:String):List<JSONObject> {
        val result=call(JSONObject().put("action","fills")
            .put("orderId",orderId))
        val rows=result.optJSONArray("fills")?:JSONArray()
        return (0 until rows.length()).map {rows.getJSONObject(it)}
    }
    fun patternLiveEnabled():Boolean {
        val j=call(JSONObject().put("action","capabilities"))
        if(j.optString("patternScheduleVersion")!=KalshiSlowBulkStrategy.VERSION ||
            j.optString("patternExitVersion")!="off-minute-fok-entry-v1" ||
            j.optString("patternRiskVersion")!="fresh-balance-v1" ||
            j.optString("patternDiscoveryVersion")!="next-market-v1" ||
            j.optString("patternStreamVersion")!="btc-full-window-recording-v2" ||
            j.optString("patternManagedCycleVersion")!=KalshiSlowBulkStrategy.VERSION ||
            j.optString("patternClockVersion")!="monotonic-server-clock-v1")
            error("VERCEL_SERVER_UPDATE_PENDING")
        repeat(2){if(!KalshiServerClock.ready())call(JSONObject().put("action","capabilities"))}
        require(KalshiServerClock.ready()){"SERVER_CLOCK_SYNC_UNAVAILABLE"}
        return j.optBoolean("patternLiveExecutionEnabled",false)
    }
    data class PatternMarket(val ticker:String,val close:Instant,val proof:String,val exchangeIndex:Int,val targetUsd:Double=0.0)
    data class PatternSample(val quote:KalshiPatternCatalog.Quote,val proof:String,val close:Instant)
    data class PatternReceipt(val orderId:String,val filled:BigDecimal,val token:String,
        val requested:BigDecimal?,val budgetCents:Long?,val equityCents:Long?,val cashCents:Long?,val exchangeCashCents:Long?,val limitUnits:Int?,
        // Legacy resting order: quantity still unfilled on the book.
        // remaining>0 = order resting (filled may be 0 or partial);
        // remaining==0 = order done (fully filled or zero-filled).
        val remaining:BigDecimal=BigDecimal.ZERO)
    data class PatternFill(val quantity:BigDecimal,val notionalMicros:Long,val feeMicros:Long)
    fun patternCurrentMarket(coin:String,nextCloseMs:Long?=null):PatternMarket? {
        require(coin in KalshiPatternCatalog.monitoredCoins)
        val request=JSONObject().put("action","pattern_current_market").put("coin",coin)
        if(nextCloseMs!=null)request.put("nextCloseMs",nextCloseMs)
        val m=call(request)
            .optJSONObject("market") ?: return null
        val ticker=m.getString("ticker")
        require(KalshiPatternCatalog.coinFor(ticker)==coin)
        val close=Instant.parse(m.getString("close_time"))
        require(nextCloseMs==null||close.toEpochMilli()==nextCloseMs)
        val proof=m.getString("marketProof")
        require(proof.length in 40..8192)
        return PatternMarket(ticker,close,proof,m.optInt("exchangeIndex",-1),m.optDouble("floor_strike",m.optDouble("targetUsd",0.0)))
    }
    data class PatternBatch(val samples:List<PatternSample>,val diagnostics:JSONObject?)
    fun patternSamples(markets:List<PatternMarket>,targetMs:Long,direct:Boolean=false):PatternBatch {
        if(markets.isEmpty())return PatternBatch(emptyList(),null)
        require(markets.size<=9 && targetMs%60_000L==0L)
        val response=call(JSONObject().put("action",if(direct)"pattern_live_samples" else "pattern_samples")
            .put("targetMs",targetMs).put("allowOneSided",direct).put("markets",JSONArray(markets.map{it.proof})))
        val array=response.getJSONArray("samples")
        val samples=(0 until array.length()).map { i ->
            val j=array.getJSONObject(i)
            val ticker=j.getString("ticker")
            val close=Instant.parse(j.getString("closeTime"))
            require(markets.any{it.ticker==ticker&&it.close==close})
            val bid=BigDecimal(j.getInt("yesBid")).movePointLeft(2)
            val ask=BigDecimal(j.getInt("yesAsk")).movePointLeft(2)
            val proof=j.getString("proof")
            require(proof.length in 40..8192 && bid<ask &&
                if(direct) bid>=BigDecimal.ZERO && ask<=BigDecimal(100) &&
                    (bid>BigDecimal.ZERO || ask<BigDecimal(100))
                else bid>BigDecimal.ZERO && ask<BigDecimal(100))
            PatternSample(KalshiPatternCatalog.Quote(ticker,Instant.ofEpochMilli(j.getLong("observedAt")),bid,ask),proof,close)
        }.also { require(it.map{q->q.quote.market}.distinct().size==it.size) }
        return PatternBatch(samples,response.optJSONObject("diagnostics"))
    }
    // Exit-only observation: never insert these quotes into minute entry history.
    fun patternExitSample(market:PatternMarket,side:String,position:PatternReceipt):PatternSample? {
        require(side=="YES"||side=="NO")
        val j=call(JSONObject().put("action","pattern_exit_sample").put("position",position.token))
            .optJSONObject("sample")?:return null
        val ticker=j.getString("ticker")
        val close=Instant.parse(j.getString("closeTime"))
        require(ticker==market.ticker && close==market.close && j.getInt("exchangeIndex")==market.exchangeIndex)
        val bid=BigDecimal(j.getInt("yesBid")).movePointLeft(2)
        val ask=BigDecimal(j.getInt("yesAsk")).movePointLeft(2)
        val proof=j.getString("proof")
        val q=KalshiPatternCatalog.Quote(ticker,Instant.ofEpochMilli(j.getLong("observedAt")),bid,ask)
        require(proof.length in 40..8192 && q.bid(side)>BigDecimal.ZERO && q.bid(side)<BigDecimal(100))
        return PatternSample(q,proof,close)
    }
    internal fun patternReceipt(j:JSONObject):PatternReceipt = parsePatternReceipt(j)
    fun patternFundingPlan(market:PatternMarket,anchor:Long,wager:Long,fast:Boolean=false):JSONObject =
        call(JSONObject().put("action","pattern_funding_plan").put("market",market.proof)
            .put("anchorCents",anchor).put("wagerCents",wager).put("manual",true).put("fast",fast).put("managedCycle",fast))

    fun patternFundingSubmit(proof:String):JSONObject =
        callSerial(JSONObject().put("action","pattern_funding_submit").put("proof",proof),urgent=true)

    fun patternFundingStatus(clientId:String):JSONObject =
        call(JSONObject().put("action","pattern_funding_status").put("clientId",clientId))

    fun patternBuy(rule:KalshiPatternCatalog.Rule,hitPrior:PatternSample,hit:PatternSample,prior:PatternSample,entry:PatternSample,markUnits:Int,cycle:Int,percent:Double,anchor:Long,wager:Long,mode:String="initial",dt30Ms:Long=-1L,hit40AtMs:Long=0L,marketProof:String?=null,btcHistory:org.json.JSONArray?=null,dailyNetCents:Long=0L,firstDay:Boolean=false):PatternReceipt {
        if(inRateLimitCooldown())error("HTTP_429_KALSHI_RATE_LIMITED")
        // markUnits = entry ask in hundredths of a cent (leave
        // crossing landing price, once per market, hold).
        // mode initial; classification seed carries hit-10 evidence.
        return patternReceipt(callSerial(JSONObject().put("action","pattern_buy")
            .put("hitPrior",hitPrior.proof).put("hit",hit.proof)
            .put("prior",prior.proof).put("entry",entry.proof).put("ruleId",rule.id)
            .put("mirrored",rule.mirrored).put("markUnits",markUnits).put("cycle",cycle).put("percent",percent).put("mode",mode)
            .put("dt30Ms",dt30Ms).put("hit40AtMs",hit40AtMs)
            .put("linesChecksum",KalshiSlowBulkLines.CHECKSUM_SHA256)
            .put("anchorCents",anchor).put("wagerCents",wager).put("requireFunded",true)
            .put("strategyVersion",KalshiSlowBulkStrategy.VERSION)
            .put("market",marketProof?:org.json.JSONObject.NULL)
            .put("btcHistory",btcHistory?:org.json.JSONArray())
            .put("dailyNetCents",dailyNetCents).put("firstDay",firstDay),urgent=true))
    }
    fun patternSell(position:PatternReceipt,quote:PatternSample,attempt:Int,floorUnits:Int?=null,marketProof:String?=null,btcHistory:org.json.JSONArray?=null):PatternReceipt {
        if(inRateLimitCooldown())error("HTTP_429_KALSHI_RATE_LIMITED")
        return patternReceipt(callSerial(JSONObject().put("action","pattern_sell")
            .put("position",position.token).put("quote",quote.proof).put("attempt",attempt)
            .put("floorUnits",floorUnits?:org.json.JSONObject.NULL)
            .put("strategyVersion",KalshiSlowBulkStrategy.VERSION)
            .put("market",marketProof?:org.json.JSONObject.NULL)
            .put("btcHistory",btcHistory?:org.json.JSONArray()),urgent=true))
    }
    fun patternFills(receipt:PatternReceipt):PatternFill {
        val j=call(JSONObject().put("action","pattern_fills").put("position",receipt.token))
        val q=j.getString("quantity").toBigDecimal()
        val n=j.getLong("notionalMicros");val f=j.getLong("feeMicros")
        // Actual fills are truth: receipt fill_count can under-report
        // (live zero-fill that really filled 1). Never below receipt.
        require(q.compareTo(receipt.filled)>=0 && q<=BigDecimal(1000) && n>=0 && f>=0)
        return PatternFill(q,n,f)
    }
    data class AdoptedPosition(val side:String,val cycle:Int,val receipt:PatternReceipt)
    fun patternAdoptPosition(ticker:String):AdoptedPosition {
        require(Regex("^KXBTC15M-[A-Za-z0-9-]+$").matches(ticker))
        val j=call(JSONObject().put("action","pattern_adopt_position").put("ticker",ticker))
        require(j.getString("ticker")==ticker)
        val side=j.getString("side");require(side in setOf("YES","NO"))
        return AdoptedPosition(side,j.getInt("cycle").coerceIn(1,1000),patternReceipt(j))
    }
    fun patternOpenPositions():List<Pair<String,BigDecimal>> {
        val j=call(JSONObject().put("action","pattern_open_position"))
        val a=j.getJSONArray("positions");val out=mutableListOf<Pair<String,BigDecimal>>()
        for(i in 0 until a.length()){val o=a.getJSONObject(i)
            out+=o.getString("ticker") to o.getString("quantity").toBigDecimal()}
        return out
    }
    fun patternMarketAudits(sinceMs:Long):org.json.JSONArray =
        call(JSONObject().put("action","pattern_market_audits").put("sinceMs",sinceMs))
            .optJSONArray("audits")?:org.json.JSONArray()
    fun patternBtcHistory():org.json.JSONArray =
        call(JSONObject().put("action","pattern_btc_history")).optJSONArray("btcHistory")?:org.json.JSONArray()
    fun reviewFastClaim(ticker:String):JSONObject {
        require(Regex("^KXBTC15M-[A-Za-z0-9-]+$").matches(ticker))
        val j=call(JSONObject().put("action","pattern_review_fast_claim").put("ticker",ticker))
        require(j.getString("ticker")==ticker)
        return j
    }
    data class RecoveredEntry(val ticker:String,val orderId:String,val fill:PatternFill,val revenueMicros:Long,val settledAt:Long,
        val saleMicros:Long=0,val settlementMicros:Long=revenueMicros,val exitQuantity:BigDecimal=BigDecimal.ZERO,
        val reentryQuantity:BigDecimal=BigDecimal.ZERO)
    fun recoverSettledEntry(ticker:String,orderId:String,side:String):RecoveredEntry {
        require(KalshiPatternCatalog.coinFor(ticker)!=null && side in setOf("YES","NO"))
        require(Regex("^[-A-Za-z0-9]{8,128}$").matches(orderId))
        val j=call(JSONObject().put("action","pattern_recover_settled").put("ticker",ticker)
            .put("orderId",orderId).put("side",side).put("managedCycle",ticker.startsWith("KXBTC15M-")))
        require(j.getString("ticker")==ticker && j.getString("orderId")==orderId)
        val q=j.getString("quantity").toBigDecimal()
        val n=j.getLong("notionalMicros");val f=j.getLong("feeMicros")
        val revenue=j.getLong("revenueMicros");val at=j.getLong("settledAt")
        require(q.signum()>0 && q<=BigDecimal(1000) && n>0 && f>=0 && revenue>=0 &&
            at>0 && at<=KalshiServerClock.nowMs()+KalshiServerClock.uncertaintyMs())
        if(!ticker.startsWith("KXBTC15M-"))return RecoveredEntry(ticker,orderId,PatternFill(q,n,f),revenue,at)
        val sale=j.getLong("saleMicros");val payout=j.getLong("settlementMicros")
        val exited=j.getString("exitQuantity").toBigDecimal();val reentered=j.getString("reentryQuantity").toBigDecimal()
        require(sale>=0&&payout>=0&&sale+payout==revenue&&exited>=BigDecimal.ZERO&&exited<=q&&
            reentered>=BigDecimal.ZERO&&reentered<=q&&(reentered.signum()==0||exited.compareTo(q)==0))
        return RecoveredEntry(ticker,orderId,PatternFill(q,n,f),revenue,at,sale,payout,exited,reentered)
    }
    fun patternStatus(ticker:String):JSONObject {
        require(KalshiPatternCatalog.coinFor(ticker)!=null)
        return call(JSONObject().put("action","pattern_market_status").put("ticker",ticker)).getJSONObject("market")
    }
    fun newClientId(ticker:String):String {
        val hex=MessageDigest.getInstance("SHA-256").digest(("kalshi-phone:"+ticker).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return listOf(hex.substring(0,8),hex.substring(8,12),"4"+hex.substring(13,16),
            "8"+hex.substring(17,20),hex.substring(20,32)).joinToString("-")
    }
}
