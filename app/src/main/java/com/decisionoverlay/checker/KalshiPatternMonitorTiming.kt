package com.decisionoverlay.checker

import java.time.Instant

/** Use only exchange-discovered markets for the intended observation window. */
internal object KalshiPatternMonitorTiming {
    fun marketsForTarget(markets:Collection<KalshiPhoneApi.PatternMarket>,target:Instant):List<KalshiPhoneApi.PatternMarket> =
        markets.filter{target.isBefore(it.close) && !target.isBefore(it.close.minusSeconds(900)) &&
            KalshiPatternCatalog.coinFor(it.ticker)!=null}
            .groupBy{KalshiPatternCatalog.coinFor(it.ticker)}.values
            .mapNotNull{it.distinctBy{m->m.ticker}.singleOrNull()}
    fun missedMinutes(last:Long,next:Long):Long =
        if(last==Long.MIN_VALUE || next<=last)0L else (next-last-1L).coerceAtLeast(0L)
}
