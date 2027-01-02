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
    @Test fun streamWantedLeave10WatchesFromStart(){
        // Leave-10: server watches from market start and from hit-10
        // onward so the leave crossing in the last 150s is not missed.
        assertTrue(streamWanted(false,false,false,false,true,false))
        // Done market (ordered, nothing resting): no watch.
        assertFalse(streamWanted(false,false,false,false,false,false))
        // Ineligible/done verdict: never watched/bought.
        assertFalse(streamWanted(false,false,false,false,false,true))
        assertFalse(streamWanted(true,false,false,false,false,true)) // even in takeover
        // Takeover: server watches/trades autonomously.
        assertTrue(streamWanted(true,false,false,false,false,false))
        // Exposure/pending/review always keep the stream, ineligible or not.
        // (Resting orders pass watchMarket=true: closing would cancel.)
        assertTrue(streamWanted(false,true,false,false,false,true))
        assertTrue(streamWanted(false,false,true,false,false,true))
        assertTrue(streamWanted(false,false,false,true,false,true))
        // Arm blocks only ineligible/holding/ordered/rejected>=3.
        assertFalse(leave10ArmBlocked(false,false,false,false,0)) // unclassified arms
        assertFalse(leave10ArmBlocked(true,true,false,false,2)) // locked/eligible arms
        assertTrue(leave10ArmBlocked(true,false,false,false,0)) // ineligible
        assertTrue(leave10ArmBlocked(true,true,true,false,0)) // holding
        assertTrue(leave10ArmBlocked(true,true,false,true,0)) // ordered once
        assertTrue(leave10ArmBlocked(false,false,false,false,3)) // rejected cap
        // STOP -> START same market (Andrew 2027-01-02): resume arms
        // the current market with the newly chosen stake only when the
        // exchange proved no order yet and the first leave has not
        // already decided. Attached order = already traded (adopt or
        // stand down, never double-buy); classified = first leave
        // already decided, never chase a later crossing.
        assertTrue(restartResumeArms(null,false,false))
        assertFalse(restartResumeArms("order-1",false,false))
        assertFalse(restartResumeArms(null,true,false)) // filtered first leave
        assertFalse(restartResumeArms(null,true,true)) // eligible first leave already passed
        assertFalse(restartResumeArms("order-1",true,true))
        assertEquals("SERVER_TAKEOVER",feedLabel(false,Long.MAX_VALUE,true))
        assertEquals("CONNECTED",feedLabel(true,Long.MAX_VALUE,true))
    }
    @Test fun balanceAlertNotFiredDuringReviewExposure(){
        assertFalse(balanceTooLowAlert(true,true,false,50L)) // disconnect review
        assertFalse(balanceTooLowAlert(true,false,false,50L))
        assertFalse(balanceTooLowAlert(true,false,true,50L))
        assertTrue(balanceTooLowAlert(true,false,true,10L))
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

    @Test fun rolloverSellStreamEndHoldsNeverForceStops(){
        // Live 2026-12-19 04:44: buy NO 40 cycle2, sell arm guard=false,
        // market roll STREAM_END (failure=null) force-stopped holding;
        // position settled winner +48c but trader dead. Planned ends and
        // at/after-close ends hold/re-arm; server-only: no end locks.
        val close=1_000_000L
        assertTrue(sellStreamEndHolds(null,close,close)) // roll at close
        assertTrue(sellStreamEndHolds(null,close,close-60_000L)) // planned roll, re-arm same market
        assertTrue(sellStreamEndHolds("MARKET_ROLL_OR_EXPOSURE",close,close-60_000L))
        assertTrue(sellStreamEndHolds("MARKET_CLOSED",close,close))
        assertTrue(sellStreamEndHolds("STREAM_ROTATE",close,close-60_000L))
        assertTrue(sellStreamEndHolds("STREAM_OVERFLOW",close,close-60_000L))
        assertTrue(sellStreamEndHolds("STREAM_DISCONNECTED",close,close+1L)) // closed: hold to settlement
        assertTrue(sellStreamEndHolds("STREAM_DISCONNECTED",close,close-60_000L)) // server-only: never lock
        assertTrue(sellStreamEndHolds("UPSTREAM_CLOSED",close,close-60_000L))
        assertTrue(sellStreamEndHolds("RELAY_SEQUENCE_GAP",close,close-60_000L))
    }
    @Test fun badMessageWhileSellArmedRearmsNeverForceStops(){
        // Live 2026-12-22 10:09: server deployed fill_corrected
        // mid-run; 1050 phone STREAM_BAD_MESSAGE -> FORCE_STOP,
        // 2 NO @39 unmanaged. Bad message = local parse failure,
        // outcomes before it already processed, position known:
        // reconnect + re-arm sell same lines, no force-stop.
        val close=1_000_000L
        assertTrue(streamBadMessageRearms("STREAM_BAD_MESSAGE"))
        assertFalse(streamBadMessageRearms("STREAM_DISCONNECTED"))
        assertFalse(streamBadMessageRearms(null))
        assertTrue(sellStreamEndHolds("STREAM_BAD_MESSAGE",close,close-60_000L))
        // Live 2026-12-31 19:28 build 1099: disconnect while holding
        // 4 YES force-stopped + session reset; server-only design:
        // phone stream loss never locks, server owns sell watch.
        assertTrue(sellStreamEndHolds("STREAM_DISCONNECTED",close,close-60_000L))
    }
    @Test fun fastUnknownFlatDegradesExposureLocks(){
        assertTrue(fastUnknownDegrades(false))
        assertFalse(fastUnknownDegrades(true))
    }
    @Test fun fastResultNoMarketFlatDegradesExposureLocks(){
        // Live 2026-12-21 build 1044: repeat buy filled, result frame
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
    @Test fun autoRepeatArmBlocksRotationUntilFrameOrDeadline(){
        // Live 2026-12-20 17:15: rotation after line sell armed the
        // repeat buy at 70 when price already 72-73; cross never fired.
        assertTrue(autoRepeatBlocksRotation("KXBTC15M-X",0L,1000L,"KXBTC15M-X"))
        assertTrue(autoRepeatBlocksRotation(null,5000L,1000L,"KXBTC15M-X")) // frame expected
        assertFalse(autoRepeatBlocksRotation(null,1000L,1000L,"KXBTC15M-X")) // deadline: fallback
        assertFalse(autoRepeatBlocksRotation(null,0L,1000L,"KXBTC15M-X"))
        assertFalse(autoRepeatBlocksRotation("KXBTC15M-Y",0L,1000L,"KXBTC15M-X"))
    }
    @Test fun wifiOutageBackoffAndReviewScope(){
        // Live 2026-12-21 20:38-20:53 wifi out: 8s stream churn,
        // review blocked next market, false balance-too-low alert.
        assertEquals(60_000L,streamRetryDelayMs("STREAM_DISCONNECTED",60_000L))
        assertEquals(1_000L,streamRetryDelayMs("STREAM_DISCONNECTED",1_000L))
        assertEquals(60_000L,streamRetryDelayMs("HTTP_429_KALSHI_RATE_LIMITED",1_000L))
        assertEquals(60_000L,streamRetryDelayMs("STREAM_HTTP_409_FAST_ARM_INVALID",1_000L))
        // Closed-market review does not block the next market; same
        // market and pre-close review still block; global gate blocks.
        assertFalse(reviewBlocksEntry("KXBTC15M-A",1000L,"KXBTC15M-B",1000L))
        assertTrue(reviewBlocksEntry("KXBTC15M-A",1000L,"KXBTC15M-A",2000L))
        assertTrue(reviewBlocksEntry("KXBTC15M-A",1000L,"KXBTC15M-B",999L))
        assertTrue(reviewBlocksEntry("KXBTC15M-A",1000L,null,2000L))
        assertFalse(reviewBlocksEntry(null,0L,"KXBTC15M-B",2000L))
        // Alert names connectivity, never balance, during wifi/review.
        assertTrue(KalshiSlowBulkStrategy.noTradeReason(false,0,0,true)
            .startsWith("Connection lost"))
        assertEquals("Balance too low to trade",
            KalshiSlowBulkStrategy.noTradeReason(true,0,0,true))
    }

    @Test fun serverExitOwnerBlocksPhoneSellUntilFlat(){
        // Live 2026-12-22 08:26 build 1049: server line sell filled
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
