package com.decisionoverlay.checker
import org.junit.Test
import org.junit.Assert.*

class KalshiLedgerRulesTest {
    /** Flat-after-sell (OPEN) and EXIT_PENDING rows must reconcile at the
     * next START; excluding them stranded the market and its P&L. */
    @Test fun recoveryIncludesSoldAndExitPendingRows(){
        assertTrue(KalshiLedgerRules.isRecoveryStatus("CLAIMED"))
        assertTrue(KalshiLedgerRules.isRecoveryStatus("OPEN"))
        assertTrue(KalshiLedgerRules.isRecoveryStatus("EXIT_PENDING"))
        assertFalse(KalshiLedgerRules.isRecoveryStatus("SETTLED"))
        assertFalse(KalshiLedgerRules.isRecoveryStatus("NO_FILL"))
    }

    /** Dead-zone claims are rule 95; legacy rows are 94. Both review. */
    @Test fun fastReviewCoversDeadZoneAndLegacyRules(){
        assertTrue(KalshiLedgerRules.isFastReviewRule(95))
        assertTrue(KalshiLedgerRules.isFastReviewRule(94))
        assertFalse(KalshiLedgerRules.isFastReviewRule(93))
        assertEquals(95,KalshiDeadZoneStrategy.RULE_ID)
    }

    /** Legacy 94 settlement recovered after upgrade still moves balance. */
    @Test fun liveBalanceRulesIncludeLegacy94(){
        for(rule in listOf(91,92,93,94,95))
            assertTrue("rule $rule",KalshiLedgerRules.appliesToLiveBalance(rule))
        assertFalse(KalshiLedgerRules.appliesToLiveBalance(90))
        assertFalse(KalshiLedgerRules.appliesToLiveBalance(96))
    }

    /** Review locks clear after clean recovery; drawdown locks do not. */
    @Test fun onlyReviewLocksUnlockAfterCleanRecovery(){
        for(reason in listOf("FAST_ENTRY_REVIEW: EXCHANGE_ORDER_FOUND",
            "DEADZONE_ENTRY_REVIEW: HTTP_502_TIMEOUT",
            "DEADZONE_EXIT_REVIEW: HTTP_502_TIMEOUT",
            "PATTERN_ACCOUNTING_REVIEW: HTTP_409_X",
            "UNRESOLVED_POSITION_REVIEW","UNKNOWN_ORDER: review Kalshi executions",
            // Live 2026-12-18 23:05: clean +$0.03 recovery, START locked.
            "DEADZONE_SELL_STREAM_LOST market=KXBTC15M-X",
            "DEADZONE_FAST_SELL_UNKNOWN","DEADZONE_FAST_UNKNOWN"))
            assertTrue(reason,KalshiLedgerRules.unlockableReviewReason(reason))
        for(reason in listOf("50% drawdown: automatic trading locked",
            "50% session drawdown: automatic trading locked","INVALID_ANCHOR","USER_STOP"))
            assertFalse(reason,KalshiLedgerRules.unlockableReviewReason(reason))
    }

    /** Schema <=3 CREATE already has percent; ALTER must be skipped. */
    @Test fun migrationAddsOnlyMissingColumns(){
        val v3=setOf("id","balance_cents","trail_cents","session_anchor","percent")
        assertFalse(KalshiLedgerRules.needsColumn(v3,"percent"))
        assertFalse(KalshiLedgerRules.needsColumn(v3,"session_anchor"))
        val v7=setOf("id","balance_cents","trail_cents","session_anchor")
        assertTrue(KalshiLedgerRules.needsColumn(v7,"percent"))
        val v5daily=setOf("id","day","opening_cents")
        assertTrue(KalshiLedgerRules.needsColumn(v5daily,"paused"))
    }

    /** Review lock + nothing unresolved reaches the START unlock flow;
     * drawdown locks and unresolved-with-no-target stay blocked. */
    @Test fun startGateAdmitsUnlockableReviewLockWithNothingUnresolved(){
        for(reason in listOf("FAST_ENTRY_REVIEW: X","DEADZONE_ENTRY_REVIEW: X",
            "DEADZONE_EXIT_REVIEW: X","PATTERN_ACCOUNTING_REVIEW: X",
            "UNRESOLVED_POSITION_REVIEW"))
            assertTrue(reason,canStartOrRecover(false,true,reason,false,false,false))
        // Funding pending alone is not a gate input: START reconciles it.
        assertTrue(canStartOrRecover(false,false,"STOPPED",false,false,false))
        assertTrue(canStartOrRecover(false,true,"DEADZONE_ENTRY_REVIEW: X",true,true,false))
        assertTrue(canStartOrRecover(false,true,"50% drawdown: automatic trading locked",true,false,true))
        assertFalse(canStartOrRecover(false,true,"50% drawdown: automatic trading locked",false,false,false))
        assertFalse(canStartOrRecover(false,true,"DEADZONE_ENTRY_REVIEW: X",true,false,false))
        assertFalse(canStartOrRecover(false,false,"STOPPED",true,false,false))
        assertFalse(canStartOrRecover(true,false,"TRADING_ACTIVE",false,false,false))
    }

    /** Live 2026-12-18 16:23: provisional sell filled before buy
     * accounting, row CLAIMED -> EXIT_PENDING must be allowed, and buy
     * accounting landing after must not reopen the exit. */
    @Test fun provisionalSellBeforeBuyAccounting(){
        assertTrue(KalshiLedgerRules.canExitPendingFrom("CLAIMED"))
        assertTrue(KalshiLedgerRules.canExitPendingFrom("OPEN"))
        assertTrue(KalshiLedgerRules.canExitPendingFrom("EXIT_PENDING"))
        assertFalse(KalshiLedgerRules.canExitPendingFrom("SETTLED"))
        assertEquals("EXIT_PENDING",KalshiLedgerRules.statusAfterBuyAccounting("EXIT_PENDING"))
        assertEquals("OPEN",KalshiLedgerRules.statusAfterBuyAccounting("CLAIMED"))
        assertTrue(KalshiLedgerRules.unlockableReviewReason(
            "DEADZONE_FAST_SELL_REVIEW: EXIT_PENDING_ROW_MISMATCH ticker=X"))
    }

    @Test fun pnlCentsRoundsHalfUpAwayFromZero(){
        assertEquals(89L,KalshiLedgerRules.pnlCents(890_000))
        assertEquals(1L,KalshiLedgerRules.pnlCents(5_000))   // 0.5c -> 1c
        assertEquals(-1L,KalshiLedgerRules.pnlCents(-5_000)) // -0.5c -> -1c
        assertEquals(0L,KalshiLedgerRules.pnlCents(4_999))
        assertEquals(-123L,KalshiLedgerRules.pnlCents(-1_234_567))
    }
}
