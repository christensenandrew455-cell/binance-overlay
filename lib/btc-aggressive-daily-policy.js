"use strict";

// Pure, opt-in research policy. Not wired to any production order route.
// Prices are integer hundredths of a cent (5500 = 55 cents).
const VERSION = "btc-6m-yes-daily-30-v1";
const RULE = Object.freeze({series:"KXBTC15M",side:"YES",minutesLeft:6,minAsk:5500,maxAsk:7400,
  startHourET:8,endHourET:20,stakePercent:30,stopDistance:6500,trailDistance:6500,trailActivation:2000,
  takeProfit:null});
const eastern = new Intl.DateTimeFormat("en-US",{timeZone:"America/New_York",year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",hourCycle:"h23"});
function easternParts(ms) {
  if (!Number.isSafeInteger(ms)) throw Error("INVALID_TIME");
  const p=Object.fromEntries(eastern.formatToParts(new Date(ms)).map(x=>[x.type,x.value]));
  return {day:p.year+"-"+p.month+"-"+p.day,hour:Number(p.hour)};
}
function signal(q) {
  if (!q || typeof q.ticker!=="string" || !/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker) ||
    !Number.isSafeInteger(q.observedAt) || !Number.isSafeInteger(q.yesAsk) ||
    q.yesAsk<RULE.minAsk || q.yesAsk>RULE.maxAsk) return false;
  const close=Date.parse(q.closeTime);
  if (!Number.isFinite(close)) return false;
  const target=close-RULE.minutesLeft*60000;
  // Existing application's two-second checkpoint convention; missed quotes skip.
  const hour=easternParts(target).hour;
  return q.observedAt>=target && q.observedAt<=target+2000 && hour>=RULE.startHourET && hour<RULE.endHourET;
}
function money(x) { if (!Number.isSafeInteger(x)||x<0) throw Error("INVALID_MONEY"); return x; }
function dailyBudget({dayOpeningEquityCents,cashCents,equityCents,initialEquityCents}) {
  const base=money(dayOpeningEquityCents),cash=money(cashCents),equity=money(equityCents),initial=money(initialEquityCents);
  if (!initial || cash>equity) throw Error("INVALID_RISK_STATE");
  if (equity<=Math.floor(initial/2)) return {locked:true,targetCents:0,availableCents:0};
  const target=Number(BigInt(base)*30n/100n);
  // No borrowing, no automatic increases after a winner within the same ET day.
  return {locked:false,targetCents:target,availableCents:Math.min(target,cash)};
}
function exitState({entry,peak,bid}) {
  if (![entry,peak,bid].every(Number.isSafeInteger)||entry<1||entry>=10000||peak<entry||peak>=10000||bid<0||bid>=10000)
    throw Error("INVALID_POSITION_QUOTE");
  const nextPeak=Math.max(peak,bid);
  // Zero denotes no executable bid, not a confirmed sale.
  if (!bid) return {peak:nextPeak,reason:null};
  if (bid<=entry-RULE.stopDistance) return {peak:nextPeak,reason:"stop_loss"};
  if (nextPeak>=entry+RULE.trailActivation && bid<=nextPeak-RULE.trailDistance)
    return {peak:nextPeak,reason:"trailing_stop"};
  return {peak:nextPeak,reason:null};
}
module.exports={VERSION,RULE,easternParts,signal,dailyBudget,exitState};
