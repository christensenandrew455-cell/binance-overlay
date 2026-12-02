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

/** The Kalshi private key remains in Vercel; the phone sends no Kalshi credentials. */
internal class KalshiPhoneApi(private val context: Context) {
    companion object {
        private const val API_URL = "https://binance-overlay.vercel.app/api/kalshi"
        @Volatile private var activeSession: String? = null
        // Shared by dashboard and service instances within this app process.
        private val requestLock = Any()
        private const val REQUEST_GAP_MS = 1000L
        private const val RATE_LIMIT_BACKOFF_MS = 60_000L
        private var nextRequestAt = 0L
        @Volatile private var cooldownUntil = 0L
        fun inRateLimitCooldown(): Boolean = SystemClock.elapsedRealtime() < cooldownUntil
    }
    private val http = OkHttpClient.Builder()
        .connectTimeout(5,TimeUnit.SECONDS)
        .readTimeout(12,TimeUnit.SECONDS)
        .callTimeout(18,TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private fun call(payload: JSONObject): JSONObject = synchronized(requestLock) {
        if(inRateLimitCooldown()) error("HTTP_429_KALSHI_RATE_LIMITED")
        val waitMs = nextRequestAt-SystemClock.elapsedRealtime()
        if(waitMs>0) SystemClock.sleep(waitMs)
        try {
            callSerial(payload)
        } finally {
            nextRequestAt=SystemClock.elapsedRealtime()+REQUEST_GAP_MS
        }
    }

    // Orders bypass the ordinary polling lock, never the exchange rate-limit cooldown.
    private val orderHttp = http.newBuilder().retryOnConnectionFailure(false).build()
    private fun callSerial(payload: JSONObject, urgent: Boolean = false): JSONObject {
        val raw=payload.toString()
        val builder=Request.Builder().url(API_URL)
            .header("Accept","application/json")
            .post(raw.toRequestBody("text/plain; charset=utf-8".toMediaType()))
        if(payload.optString("action") in setOf("order","fills","prepare_order","prepare_hourly","order_hourly")) {
            val session=activeSession ?: error("TRADING_PASSWORD_REQUIRED")
            builder.header("Authorization","Bearer $session")
        }
        val request=builder.build()
        return (if(urgent) orderHttp else http).newCall(request).execute().use { res ->
            val text=res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                if(res.code==429) {
                    val retrySeconds=res.header("Retry-After")?.toLongOrNull()?.coerceIn(0L,3600L) ?: 0L
                    cooldownUntil=SystemClock.elapsedRealtime()+maxOf(RATE_LIMIT_BACKOFF_MS,retrySeconds*1000L)
                }
                val remoteError=runCatching {JSONObject(text).optString("error")}.getOrNull()
                // Never put remote HTML, request headers or secret values into local logs.
                val code=remoteError?.takeIf { Regex("^[A-Z0-9_]{1,120}$").matches(it) }
                    ?: "NON_JSON_RESPONSE"
                error("HTTP_${res.code}_$code")
            }
            runCatching {JSONObject(text)}
                .getOrElse {error("SERVER_JSON_INVALID_${res.code}")}
        }
    }
    fun quoteStream(ticker:String):KalshiQuoteStream {
        require(Regex("^KXBTC15M-[A-Za-z0-9-]+$").matches(ticker))
        val token=activeSession ?: error("TRADING_PASSWORD_REQUIRED")
        // Separate long-lived response from serialized REST account requests.
        val request=Request.Builder().url(API_URL)
            .header("Accept","application/x-ndjson")
            .header("Authorization","Bearer $token")
            .post(JSONObject().put("action","stream").put("ticker",ticker)
                .toString().toRequestBody("text/plain; charset=utf-8".toMediaType()))
            .build()
        val client=http.newBuilder().readTimeout(16,TimeUnit.SECONDS)
            .callTimeout(0,TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
        return KalshiQuoteStream(ticker,client.newCall(request))
    }
    data class Funds(val equityCents:Long,val cashCents:Long) {
        val dollars:String get()=BigDecimal(equityCents).movePointLeft(2).toPlainString()
    }
    /** A new password is required for every press of START. Never save it. */
    fun authorizeStart(password: String) {
        activeSession=null
        val j=call(JSONObject().put("action","start_session").put("password",password))
        val token=j.getString("sessionToken")
        require(token.length in 60..2048) {"TRADING_SESSION_INVALID"}
        activeSession=token
    }
    fun clearSession() { activeSession=null }
    fun hasSession(): Boolean = !activeSession.isNullOrBlank()

    fun tradingEnabled():Boolean {
        val result=call(JSONObject().put("action","capabilities"))
        if(result.optString("scheduleVersion")!="hourly-30-40-v1") error("VERCEL_SERVER_UPDATE_PENDING")
        return result.optBoolean("tradingEnabled",false)
    }
    fun balance():Funds {
        val j=call(JSONObject().put("action","balance"))
        val equity=j.getLong("equityCents")
        val cash=j.getLong("cashCents")
        require(equity>=0&&cash>=0&&cash<=equity){"Invalid Kalshi balance"}
        return Funds(equity,cash)
    }
    data class Market(val ticker:String,val closeTime:Instant,val status:String)
    fun currentMarket(now:Instant,coin:String="BTC"):Market? {
        require(coin in BinanceFullTimingResearch.hourlySchedule.keys && BinanceFullTimingResearch.hourlySchedule[coin].orEmpty().isNotEmpty())
        val j=call(JSONObject().put("action","current_market").put("coin",coin))
        val m=j.optJSONObject("market") ?: return null
        val ticker=m.getString("ticker")
        val close=Instant.parse(m.getString("close_time"))
        if(!ticker.startsWith("KX"+coin+"15M-")||now.isBefore(close.minusSeconds(900))||
            !now.isBefore(close))return null
        return Market(ticker,close,m.optString("status"))
    }
    fun market(ticker:String):JSONObject {
        require(Regex("^KX(BTC|ETH|SOL|XRP|DOGE|BNB|HYPE)15M-[A-Za-z0-9-]+$").matches(ticker))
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
    fun prepareHourly(ticker:String,signalEnd:Long,outcome:String):Prepared {
        val j=call(JSONObject().put("action","prepare_hourly").put("ticker",ticker).put("signalEnd",signalEnd).put("outcome",outcome))
        val funds=Funds(j.getLong("equityCents"),j.getLong("cashCents"))
        require(funds.cashCents>=0 && funds.equityCents>=funds.cashCents)
        val count=j.getInt("maxCount")
        val permit=j.getString("permit")
        val exchangeIndex=j.getInt("exchangeIndex")
        val exchangeCash=j.getLong("exchangeCashCents")
        require(exchangeIndex>=0 && exchangeCash>=0 && permit.length in 40..2048)
        require(count in 0..KalshiHourlyLiveStrategy.count(KalshiHourlyLiveStrategy.budget(funds.equityCents,minOf(funds.cashCents,exchangeCash)))) {"INVALID_EXCHANGE_BUDGET"}
        return Prepared(ticker,funds,count,permit,j.getLong("expiresAt"),exchangeIndex,exchangeCash)
    }
    fun submitHourly(ticker:String,outcome:String,count:Int,permit:String):Submitted {
        require(outcome=="YES"||outcome=="NO")
        require(Regex("^KX(BTC|ETH|SOL|XRP|DOGE|BNB|HYPE)15M-[A-Za-z0-9-]+$").matches(ticker))
        require(count in 1..KalshiHourlyLiveStrategy.count(KalshiHourlyLiveStrategy.MAX_BUDGET_CENTS))
        if(inRateLimitCooldown())error("HTTP_429_KALSHI_RATE_LIMITED")
        val result=callSerial(JSONObject().put("action","order_hourly").put("ticker",ticker)
            .put("outcome",outcome).put("count",count).put("permit",permit),urgent=true)
        return Submitted(result.optString("clientId"),
            result.optString("orderId").takeIf { it.isNotBlank() && it!="null" },
            result.optString("fillCount").toBigDecimalOrNull(),
            result.optString("remainingCount").toBigDecimalOrNull(),result.optJSONObject("timing"))
    }
    fun fills(orderId:String):List<JSONObject> {
        val result=call(JSONObject().put("action","fills")
            .put("orderId",orderId))
        val rows=result.optJSONArray("fills")?:JSONArray()
        return (0 until rows.length()).map {rows.getJSONObject(it)}
    }
    fun newClientId(ticker:String):String {
        val hex=MessageDigest.getInstance("SHA-256").digest(("kalshi-phone:"+ticker).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return listOf(hex.substring(0,8),hex.substring(8,12),"4"+hex.substring(13,16),
            "8"+hex.substring(17,20),hex.substring(20,32)).joinToString("-")
    }
}
