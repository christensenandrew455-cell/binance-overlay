package com.decisionoverlay.checker

import java.math.BigDecimal

/** Pure quantity accounting for the per-market aggregate ledger row.
 *
 * quantity  = total actually-filled buy quantity across all cycles.
 * remaining = currently held quantity (buys minus sells).
 *
 * A buy receipt alone must NOT change either: patternOpen adds the fill
 * once. (Previously the receipt also set quantity/remaining, so every
 * first-cycle buy was double-counted and settlement threw
 * SETTLEMENT_LEDGER_QTY_MISMATCH, e.g. ledgerQty=4 verifiedQty=2 after
 * buy 2, sell 2, rejected rebuy.) A rejected/no-fill buy changes nothing.
 */
internal object KalshiSettlementQty {
    /** Aggregate after a filled buy is accounted. */
    fun afterBuy(quantity: BigDecimal?, remaining: BigDecimal?, filled: BigDecimal): Pair<BigDecimal, BigDecimal> {
        require(filled.signum() > 0)
        return Pair((quantity ?: BigDecimal.ZERO) + filled, (remaining ?: BigDecimal.ZERO) + filled)
    }

    /** Remaining after a sell fill is accounted. A sell can never exceed
     * what the ledger says is held; oversell means the ledger and the
     * exchange disagree about identity, not a rounding difference. */
    fun afterSell(remaining: BigDecimal, sold: BigDecimal): BigDecimal {
        require(sold.signum() >= 0)
        val left = remaining - sold
        require(left.signum() >= 0) { "SELL_EXCEEDS_HELD remaining=$remaining sold=$sold" }
        return left
    }

    enum class SettlementDecision { MATCH, RECONCILE_FLAT, ESCALATE }

    /** verifiedQty is total filled buy qty from the exchange aggregate.
     * Flat (remaining == 0) mismatch is bookkeeping only: reconcile to
     * verified and keep trading, never force-stop. Holding an unexplained
     * quantity still escalates, as does a corrupt negative remaining or a
     * verified quantity of zero (recovery found no buys at all, so the
     * aggregate cannot be this market's bot orders). */
    fun settlementDecision(ledgerQty: BigDecimal, verifiedQty: BigDecimal, remaining: BigDecimal?): SettlementDecision =
        when {
            verifiedQty.signum() <= 0 -> SettlementDecision.ESCALATE
            (remaining ?: BigDecimal.ZERO).signum() < 0 -> SettlementDecision.ESCALATE
            ledgerQty.compareTo(verifiedQty) == 0 -> SettlementDecision.MATCH
            (remaining ?: BigDecimal.ZERO).signum() == 0 -> SettlementDecision.RECONCILE_FLAT
            else -> SettlementDecision.ESCALATE
        }
}
