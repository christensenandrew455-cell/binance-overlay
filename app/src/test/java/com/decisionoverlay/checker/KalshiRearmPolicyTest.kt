package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*
class KalshiRearmPolicyTest {
    @Test fun plannedStreamEndsRearmFaultEndsSuppress(){
        // Live 2026-12-18: arm died at first STREAM_ROTATE (~285s) and
        // stayed phone-side all market. Planned ends must re-arm.
        assertTrue(fastIdleRearms("STREAM_ROTATE"))
        assertTrue(fastIdleRearms("MARKET_CLOSED"))
        assertTrue(fastIdleRearms("MARKET_ROLL_OR_EXPOSURE"))
        assertFalse(fastIdleRearms("INVALID_BOOK_EVENT_TypeError"))
        assertFalse(fastIdleRearms("UPSTREAM_CLOSED"))
        assertFalse(fastIdleRearms(""))
    }
    @Test fun noBuyClaimReleasesAtCloseOnlyWithNoOrderProof(){
        // Live 2026-12-18 19:29: prior claimed-no-buy market blocked
        // next market cross until close+60 settlement.
        assertTrue(noBuyClaimReleasable(true,true,true,true,false,1000L,1000L))
        assertFalse(noBuyClaimReleasable(true,true,true,false,false,1000L,1000L)) // no proof
        assertFalse(noBuyClaimReleasable(true,true,true,true,false,999L,1000L)) // before close
        assertFalse(noBuyClaimReleasable(true,false,true,true,false,1000L,1000L)) // bought
        assertFalse(noBuyClaimReleasable(true,true,false,true,false,1000L,1000L)) // receipt
        assertFalse(noBuyClaimReleasable(true,true,true,true,true,1000L,1000L)) // pending
    }
    @Test fun streamReviewOwnsClaimSettlementMustNotReleaseFirst(){
        // Live 2026-12-20 18:45 build 1039: takeover arm, stream
        // disconnect -> reviewMarket; settlement deleted claimed-no-buy
        // row; review confirm check() failed every 20s, phantom
        // exposure, availableStake=0, no trades.
        assertFalse(settlementOwnsClaim("KXBTC15M-26DEC201845-45","KXBTC15M-26DEC201845-45"))
        assertTrue(settlementOwnsClaim("KXBTC15M-26DEC201845-45","KXBTC15M-26DEC201900-00"))
        assertTrue(settlementOwnsClaim(null,"KXBTC15M-26DEC201845-45"))
        // Phantom review clears only when claim gone + nothing held.
        assertTrue(phantomReviewClearable("KXBTC15M-26DEC201845-45",false,false))
        assertFalse(phantomReviewClearable("KXBTC15M-26DEC201845-45",true,false)) // row exists: review must confirm
        assertFalse(phantomReviewClearable("KXBTC15M-26DEC201845-45",false,true)) // position/pending: never clear
        assertFalse(phantomReviewClearable(null,false,false))
    }
    @Test fun zeroFillSellRearmsServerTrigger(){
        assertTrue(exitRearmsServerSell(1,false)) // remainder incl. zero-fill
        assertFalse(exitRearmsServerSell(0,false)) // flat: buy arm path instead
        assertFalse(exitRearmsServerSell(1,true)) // STOP: no new orders
    }
    @Test fun extraPositionStaleAfterSellResumesRealStandsDown(){
        // Live 2026-12-19 12:35: sell flat, positions still showed 1.00
        // 22s later, one read stood the market down. Stale must resume.
        assertEquals("RECHECK",extraPositionVerdict(false,false,0))
        assertEquals("RECHECK",extraPositionVerdict(false,false,1))
        assertEquals("RESUME",extraPositionVerdict(true,false,1)) // cleared on recheck
        assertEquals("RESUME",extraPositionVerdict(true,false,0))
        // Real: persists through both rechecks, or unmatched buy fill.
        assertEquals("STANDDOWN",extraPositionVerdict(false,false,2))
        assertEquals("STANDDOWN",extraPositionVerdict(false,true,0))
        assertEquals("STANDDOWN",extraPositionVerdict(true,true,0))
    }
    @Test fun definiteBuyRejectionsHandNextCrossToServer(){
        assertTrue(buyRejectionRearms("HTTP_409_PATTERN_ENTRY_MOMENTUM_LOST"))
        assertTrue(buyRejectionRearms("HTTP_409_PATTERN_ENTRY_PRICE_MOVED"))
        assertTrue(buyRejectionRearms("HTTP_429_KALSHI_RATE_LIMITED"))
        assertFalse(buyRejectionRearms("HTTP_409_PATTERN_NOT_MATCHED_EVIDENCE"))
        assertFalse(buyRejectionRearms("HTTP_409_OPEN_POSITION_EXISTS"))
    }
    @Test fun phoneWatchLatchStaysOffBelow34(){
        // Simulated minute below 34: zero stream-on, incl. stale server
        // samples at 35+ from a drained queue (live thrash 14:39).
        var on=false
        repeat(150){ on=phoneWatchLatch(on,java.math.BigDecimal(28),true)
            on=phoneWatchLatch(on,java.math.BigDecimal(36),false) // stale drained
            assertFalse(on) }
        on=phoneWatchLatch(on,java.math.BigDecimal(35),true); assertTrue(on)
        on=phoneWatchLatch(on,java.math.BigDecimal("34.5"),false); assertTrue(on) // hysteresis
        on=phoneWatchLatch(on,java.math.BigDecimal(33),false); assertFalse(on)
    }
    @Test fun staleQueuedSampleCannotOscillateLatch(){
        // Live 2026-12-18 15:06: claim+arm at ask 35-39, then 24 stream
        // starts in ~40s. Recorder live ask stayed 35-39 while
        // STREAM_OFF logged sideAsk 28-33: queued server samples lagged
        // the book, flipped latch off, fresh phone poll flipped it on.
        var on=phoneWatchLatch(false,java.math.BigDecimal(36),true,0L); assertTrue(on)
        // Claim -> queued drop below 34 (stale): no stream-off, no restart.
        repeat(24){ on=phoneWatchLatch(on,java.math.BigDecimal(28),false,5_000L); assertTrue(on)
            on=phoneWatchLatch(on,java.math.BigDecimal(33),false,3_000L); assertTrue(on) }
        // Fresh drop below 34 turns off exactly once...
        on=phoneWatchLatch(on,java.math.BigDecimal(33),false,100L); assertFalse(on)
        // ...and nothing restarts it until a FRESH phone sample >=35:
        // stale drained 36, fresh server 36, fresh phone 28 all stay off.
        repeat(150){ on=phoneWatchLatch(on,java.math.BigDecimal(36),false,5_000L); assertFalse(on)
            on=phoneWatchLatch(on,java.math.BigDecimal(36),false,0L); assertFalse(on)
            on=phoneWatchLatch(on,java.math.BigDecimal(28),true,0L); assertFalse(on)
            on=phoneWatchLatch(on,java.math.BigDecimal(36),true,9_000L); assertFalse(on) }
        on=phoneWatchLatch(on,java.math.BigDecimal(35),true,0L); assertTrue(on)
    }
    @Test fun settlementRetryBacksOffAndCaps(){
        // Live 2026-12-18: permanent EXTERNAL_ORDER mismatch retried +
        // logged every 20s for 38+ min. Backoff caps at 5 minutes.
        assertEquals(20_000L,settlementRetryDelayMs(1))
        assertEquals(60_000L,settlementRetryDelayMs(2))
        assertEquals(180_000L,settlementRetryDelayMs(3))
        assertEquals(300_000L,settlementRetryDelayMs(4))
        assertEquals(300_000L,settlementRetryDelayMs(100))
    }
    @Test fun feedLabelShowsPhoneWatchHealth(){
        assertEquals("CONNECTED",feedLabel(true,Long.MAX_VALUE))
        assertEquals("PHONE_WATCH",feedLabel(false,400L))
        assertEquals("PHONE_WATCH_STALE",feedLabel(false,60_000L))
        assertEquals("WAITING",feedLabel(false,Long.MAX_VALUE))
        assertEquals("WAITING",feedLabel(false,121_000L))
    }
    @Test fun takeoverStreamAlwaysWantedPhoneWatchGated(){
        // Server Only: armed from market start, before any hit-20, and
        // stays on below 34 (no phone-watch gating at all).
        assertTrue(streamWanted(true,false,false,false,false,false))
        assertTrue(streamWanted(true,false,false,false,true,false))
        // Regular unchanged: off until hit-20 locked + phone latch on,
        // or exposure/pending/review.
        assertFalse(streamWanted(false,false,false,false,false,false))
        assertFalse(streamWanted(false,false,false,false,true,false))
        assertFalse(streamWanted(false,false,false,false,false,true))
        assertTrue(streamWanted(false,false,false,false,true,true))
        assertTrue(streamWanted(false,true,false,false,false,false))
        assertTrue(streamWanted(false,false,true,false,false,false))
        assertTrue(streamWanted(false,false,false,true,false,false))
        assertEquals("SERVER_TAKEOVER",feedLabel(false,Long.MAX_VALUE,true))
        assertEquals("CONNECTED",feedLabel(true,Long.MAX_VALUE,true))
    }
    @Test fun balanceAlertNotFiredDuringReviewExposure(){
        assertFalse(balanceTooLowAlert(true,true,false,50L)) // disconnect review
        assertFalse(balanceTooLowAlert(true,false,false,50L))
        assertFalse(balanceTooLowAlert(true,false,true,50L))
        assertTrue(balanceTooLowAlert(true,false,true,20L))
    }

    @Test fun takeoverNoPhoneFallback(){
        assertFalse(phoneBuyAllowed(true));assertTrue(phoneBuyAllowed(false))
        assertFalse(phoneSellAllowed(true,false))
        assertTrue(phoneSellAllowed(true,true)) // sell-arm fault only
        assertTrue(phoneSellAllowed(false,false))
    }

    @Test fun streamOverflowRearmsNeverLocks(){
        // Live 2026-12-18 22:43: sell-armed queue overflow force-stopped
        // holding. Overflow is local backlog; re-arm buy/sell instead.
        assertTrue(streamOverflowRearms("STREAM_OVERFLOW"))
        assertFalse(streamOverflowRearms("STREAM_DISCONNECTED"))
        assertFalse(streamOverflowRearms("UPSTREAM_CLOSED"))
        assertFalse(streamOverflowRearms(null))
    }
    @Test fun coalescingQueueDropsOldestKeepsLatest(){
        val q=java.util.concurrent.ArrayBlockingQueue<Int>(4)
        for(i in 1..4)assertEquals(0,offerCoalescing(q,i))
        assertEquals(1,offerCoalescing(q,5)) // drops 1, never throws
        assertEquals(1,offerCoalescing(q,6))
        assertEquals(1,offerCoalescing(q,7))
        assertEquals(1,offerCoalescing(q,8))
        assertEquals(listOf(5,6,7,8),q.toList())
    }

    @Test fun stalePhoneQuoteCannotRestartStreamBelow34(){
        // Live 2026-12-19 00:39: public quote stale at NO ask 43 while
        // stream book 28; dozens of starts. Unchanged phone value after
        // stream-off = zero restarts for a simulated minute; a changed
        // phone value >=35 restarts once.
        val off=java.math.BigDecimal(43)
        var starts=0
        repeat(150){ // 400ms polls, latch flips on from stale 43
            val latch=phoneWatchLatch(false,off,true,0L)
            if(phoneWatchRestartAllowed(latch,off,off))starts++ }
        assertEquals(0,starts)
        assertTrue(phoneWatchRestartAllowed(true,java.math.BigDecimal(36),off))
        assertTrue(phoneWatchRestartAllowed(true,java.math.BigDecimal(43),null))
        assertFalse(phoneWatchRestartAllowed(false,java.math.BigDecimal(36),off))
    }
    @Test fun rolloverSellStreamEndHoldsNeverForceStops(){
        // Live 2026-12-19 04:44: buy NO 40 cycle2, sell arm guard=false,
        // market roll STREAM_END (failure=null) force-stopped holding;
        // position settled winner +48c but trader dead. Planned ends and
        // at/after-close ends hold/re-arm; unplanned open-market ends lock.
        val close=1_000_000L
        assertTrue(sellStreamEndHolds(null,close,close)) // roll at close
        assertTrue(sellStreamEndHolds(null,close,close-60_000L)) // planned roll, re-arm same market
        assertTrue(sellStreamEndHolds("MARKET_ROLL_OR_EXPOSURE",close,close-60_000L))
        assertTrue(sellStreamEndHolds("MARKET_CLOSED",close,close))
        assertTrue(sellStreamEndHolds("STREAM_ROTATE",close,close-60_000L))
        assertTrue(sellStreamEndHolds("STREAM_OVERFLOW",close,close-60_000L))
        assertTrue(sellStreamEndHolds("STREAM_DISCONNECTED",close,close+1L)) // closed: hold to settlement
        assertFalse(sellStreamEndHolds("STREAM_DISCONNECTED",close,close-60_000L)) // unknown, still open
        assertFalse(sellStreamEndHolds("UPSTREAM_CLOSED",close,close-60_000L))
    }
    @Test fun badMessageWhileSellArmedRearmsNeverForceStops(){
        // Live 2026-12-22 10:09: server deployed fill_corrected
        // mid-run; 1050 phone STREAM_BAD_MESSAGE -> FORCE_STOP,
        // 2 NO @39 unmanaged. Bad message = local parse failure,
        // outcomes before it already processed, position known:
        // reconnect + re-arm sell same peak/lines, no force-stop.
        val close=1_000_000L
        assertTrue(streamBadMessageRearms("STREAM_BAD_MESSAGE"))
        assertFalse(streamBadMessageRearms("STREAM_DISCONNECTED"))
        assertFalse(streamBadMessageRearms(null))
        assertTrue(sellStreamEndHolds("STREAM_BAD_MESSAGE",close,close-60_000L))
        // Truly unknown disconnect while open still locks for review.
        assertFalse(sellStreamEndHolds("STREAM_DISCONNECTED",close,close-60_000L))
    }
    @Test fun phoneWatchRestartCooldownStopsOscillation(){
        // Live 2026-12-19: phone ask 35-38 vs stream 33-34 restarted
        // 2-3x in seconds. 35-37 waits 5s after off; >=38 immediate.
        val off=java.math.BigDecimal(37)
        assertFalse(phoneWatchRestartAllowed(true,java.math.BigDecimal(36),off,10_000L,9_000L))
        assertTrue(phoneWatchRestartAllowed(true,java.math.BigDecimal(36),off,14_000L,9_000L))
        assertTrue(phoneWatchRestartAllowed(true,java.math.BigDecimal(38),off,9_400L,9_000L))
        assertTrue(phoneWatchRestartAllowed(true,java.math.BigDecimal(35),null,9_400L,0L)) // first wake, no prior off
    }
    @Test fun fastUnknownFlatDegradesExposureLocks(){
        assertTrue(fastUnknownDegrades(false))
        assertFalse(fastUnknownDegrades(true))
    }
    @Test fun fastResultNoMarketFlatDegradesExposureLocks(){
        // Live 2026-12-21 build 1044: buyback filled, result frame
        // force-stopped NO_MARKET while flat. Degrade, never lock.
        assertTrue(fastResultNoMarketDegrades(false))
        assertFalse(fastResultNoMarketDegrades(true))
    }
    @Test fun streamOffDefersWhileArmLiveAndInvalidMarketsAtCloseIsPlanned(){
        // Live 2026-12-19 16:27: cross filled 2 NO, price fell below 34,
        // phone closed armed stream, fast_result lost, -2.00 stood down.
        assertTrue(streamOffDeferred(true,1000L,5000L))
        assertFalse(streamOffDeferred(true,5000L,5000L)) // deadline: close
        assertFalse(streamOffDeferred(false,1000L,5000L)) // no arm: close now
        assertFalse(streamOffDeferred(true,1000L,0L))
        // Live 15:14/16:59 STREAM_HTTP_400 at close (server clock +55s).
        assertTrue(invalidMarketsAtClose("STREAM_HTTP_400_INVALID_PATTERN_MARKETS",10000L,10000L))
        assertTrue(invalidMarketsAtClose("STREAM_HTTP_400_INVALID_PATTERN_MARKETS",8500L,10000L))
        assertFalse(invalidMarketsAtClose("STREAM_HTTP_400_INVALID_PATTERN_MARKETS",7000L,10000L))
        assertFalse(invalidMarketsAtClose("STREAM_ROTATE",10000L,10000L))
    }
    @Test fun autoBuybackArmBlocksRotationUntilFrameOrDeadline(){
        // Live 2026-12-20 17:15: rotation after trail sell armed
        // buyback 70 when price already 72-73; cross never fired.
        assertTrue(autoBuybackBlocksRotation("KXBTC15M-X",0L,1000L,"KXBTC15M-X"))
        assertTrue(autoBuybackBlocksRotation(null,5000L,1000L,"KXBTC15M-X")) // frame expected
        assertFalse(autoBuybackBlocksRotation(null,1000L,1000L,"KXBTC15M-X")) // deadline: fallback
        assertFalse(autoBuybackBlocksRotation(null,0L,1000L,"KXBTC15M-X"))
        assertFalse(autoBuybackBlocksRotation("KXBTC15M-Y",0L,1000L,"KXBTC15M-X"))
    }
    @Test fun wifiOutageBackoffAndReviewScope(){
        // Live 2026-12-21 20:38-20:53 wifi out: 8s stream churn,
        // review blocked next market, false balance-too-low alert.
        assertEquals(60_000L,streamRetryDelayMs("STREAM_DISCONNECTED",60_000L))
        assertEquals(1_000L,streamRetryDelayMs("STREAM_DISCONNECTED",1_000L))
        assertEquals(60_000L,streamRetryDelayMs("HTTP_429_KALSHI_RATE_LIMITED",1_000L))
        // Closed-market review does not block the next market; same
        // market and pre-close review still block; global gate blocks.
        assertFalse(reviewBlocksEntry("KXBTC15M-A",1000L,"KXBTC15M-B",1000L))
        assertTrue(reviewBlocksEntry("KXBTC15M-A",1000L,"KXBTC15M-A",2000L))
        assertTrue(reviewBlocksEntry("KXBTC15M-A",1000L,"KXBTC15M-B",999L))
        assertTrue(reviewBlocksEntry("KXBTC15M-A",1000L,null,2000L))
        assertFalse(reviewBlocksEntry(null,0L,"KXBTC15M-B",2000L))
        // Alert names connectivity, never balance, during wifi/review.
        assertTrue(KalshiDeadZoneStrategy.noTradeReason(false,0,0,true)
            .startsWith("Connection lost"))
        assertEquals("Balance too low to trade",
            KalshiDeadZoneStrategy.noTradeReason(true,0,0,true))
    }

    @Test fun serverExitOwnerBlocksPhoneSellUntilFlat(){
        // Live 2026-12-22 08:26 build 1049: server trail sell filled
        // cycle4, phone sold again attempt2, 409 force-stop locked.
        assertTrue(serverOwnsExit("KXBTC15M-26DEC220830-30","KXBTC15M-26DEC220830-30"))
        assertFalse(serverOwnsExit("KXBTC15M-26DEC220830-30","KXBTC15M-26DEC220845-45"))
        assertFalse(serverOwnsExit(null,"KXBTC15M-26DEC220830-30"))
    }
    @Test fun exitSoldPendingBuyAccountsEntryFirst(){
        // Exact 08:26 sequence: buyback filled 1@63, fill-history
        // 409-pending (position null, ledger remaining 0), server
        // sell filled 1. Entry must account before exit or the exit
        // is discarded and a phantom position is created.
        val one=java.math.BigDecimal.ONE;val zero=java.math.BigDecimal.ZERO
        assertTrue(exitNeedsEntryFirst(false,true,zero,one,one))
        // Buyback after older sell: ledger remaining covers the sell,
        // exit first so entry cannot overwrite the old position.
        assertFalse(exitNeedsEntryFirst(false,true,one,one,one))
        // Position open: normal exit-first accounting.
        assertFalse(exitNeedsEntryFirst(true,true,zero,one,one))
        // Different ticker / zero exit never reorders.
        assertFalse(exitNeedsEntryFirst(false,false,zero,one,one))
        assertFalse(exitNeedsEntryFirst(false,true,zero,zero,one))
        // Entry fill cannot cover shortfall: do not reorder into a
        // guaranteed mismatch; bounded provider check decides.
        assertFalse(exitNeedsEntryFirst(false,true,zero,java.math.BigDecimal(2),one))
    }
    @Test fun flatPositionNotFoundDegradesNeverForceStops(){
        assertTrue(flatExitDegrades("HTTP_409_PATTERN_POSITION_NOT_FOUND",true))
        assertFalse(flatExitDegrades("HTTP_409_PATTERN_POSITION_NOT_FOUND",false))
        assertFalse(flatExitDegrades("HTTP_409_PATTERN_POSITION_MISMATCH",true))
        assertFalse(flatExitDegrades("HTTP_502_PATTERN_ORDER_UNCERTAIN",true))
    }
}
