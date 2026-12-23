package com.decisionoverlay.checker

/** A lock prevents entries, not monitoring an already known position. */
internal object KalshiPositionSafety {
    fun keepMonitoring(stopped:Boolean, entriesAllowed:Boolean, knownExposure:Boolean):Boolean =
        !stopped && (entriesAllowed || knownExposure)

    // Only exact bridge errors guaranteed to occur before the exit order write.
    // SLOWBULK_SELL_ABOVE_40 is raised by the gateway exit validation before
    // the order payload is built, so no sell can exist for that attempt;
    // treating it as uncertain would strand a known position unmonitored.
    fun exitDefinitelyNotSubmitted(code:String):Boolean =
        code in setOf("HTTP_409_PATTERN_QUOTE_STALE","HTTP_409_PATTERN_MARKET_CLOSED","HTTP_503_POSITIONS_INCOMPLETE",
            // Gateway checks held quantity before building the sell
            // order, so POSITION_NOT_FOUND submitted nothing (live
            // 2026-12-22: server sell raced phone sell, force-stop).
            "HTTP_409_PATTERN_POSITION_NOT_FOUND",
            "HTTP_409_PATTERN_EXIT_NO_BID","HTTP_409_SLOWBULK_SELL_ABOVE_40","HTTP_429_KALSHI_RATE_LIMITED",
            "HTTP_429_KALSHI_ORDER_REJECTED_429_TOO_MANY_REQUESTS",
            "HTTP_409_KALSHI_ORDER_REJECTED_409_TRADING_IS_PAUSED",
            "HTTP_409_KALSHI_ORDER_REJECTED_409_EXCHANGE_IS_PAUSED")

    /** 429 is always transient: cooldown/retry, never a force-stop,
     *  flat or exposed, resolved claim or not. */
    fun isRateLimited(code:String):Boolean =
        "429" in code || "RATE_LIMITED" in code

    fun mayRetryRead(code:String, transportFailure:Boolean):Boolean =
        transportFailure || code in setOf("HTTP_409_PATTERN_FILL_HISTORY_PENDING",
            "HTTP_409_PATTERN_FILLS_NOT_RECONCILED","HTTP_429_KALSHI_RATE_LIMITED",
            "HTTP_503_PATTERN_FILLS_INCOMPLETE") ||
        listOf("HTTP_500_","HTTP_502_","HTTP_503_","HTTP_504_").any{code.startsWith(it)}
}
