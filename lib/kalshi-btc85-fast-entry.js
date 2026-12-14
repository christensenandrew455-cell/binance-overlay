"use strict";
// Rule 94: prepare both possible orders before the market window. Only the
// live server book selects a side; the phone is not in the submit path.
const crypto=require("node:crypto");
const {evidence,RULE_ID,MAX_CONTRACTS,ENTRY_UNITS}=require("./kalshi-adaptive-btc");
const {conservativeBudget,orderPayload,format,confirmedIOC}=require("./kalshi-pattern-execution");
const MAX_SIGNAL_AGE_MS=250, ARM_WARMUP_MS=270000;
function armWindow(close,now){return Number.isFinite(close)&&now>=close-ARM_WARMUP_MS&&now<close;}
function prepareFastBtc({funds,anchorCents,wagerCents,open,now=Date.now()}){
 if(open)throw Error("OPEN_POSITION_EXISTS");
 const budget=conservativeBudget({...funds,anchorCents,
   wagerCents:Math.min(wagerCents,Math.floor(funds.equityCents/20),8700),
   openExposureCents:0,limitUnits:ENTRY_UNITS,manual:true,feeReserveUnits:200});
 if(budget.locked)throw Error("PATTERN_DRAWDOWN_LOCK");
 const count=Math.min(MAX_CONTRACTS,budget.maxCount);
 if(count<1)throw Error("PATTERN_BUDGET_UNAVAILABLE");
 return {exchangeIndex:funds.exchangeIndex,budgetCents:budget.budgetCents,count,
   equityCents:funds.equityCents,cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents,
   expiresAt:now+24*60*60*1000};
}
class FastBtcEntry {
 constructor({claim,permit,kalshi,now=Date.now}){
  if(!claim||!permit||claim.exchangeIndex!==permit.exchangeIndex||
     !/^KXBTC15M-[A-Za-z0-9-]+$/.test(claim.ticker)||
     !Number.isSafeInteger(permit.expiresAt)||permit.expiresAt<=now()||
     !Number.isSafeInteger(permit.count)||permit.count<1||permit.count>MAX_CONTRACTS||
     !Number.isSafeInteger(permit.budgetCents)||permit.count*87>permit.budgetCents||
     ![permit.equityCents,permit.cashCents,permit.exchangeCashCents].every(Number.isSafeInteger)||
     permit.budgetCents>Math.min(permit.cashCents,permit.exchangeCashCents,Math.floor(permit.equityCents/20)))
   throw Error("FAST_ARM_INVALID");
  this.claim=claim;this.permit=permit;this.kalshi=kalshi;this.now=now;this.fired=false;
  const clientId=crypto.createHash("sha256").update("pattern-entry:"+claim.ticker).digest("hex").slice(0,32);
  this.orders=Object.fromEntries(["YES","NO"].map(side=>[side,orderPayload({
    ticker:claim.ticker,side,action:"BUY",count:format(permit.count*100,2),
    limit:format(ENTRY_UNITS,4),clientId,exchangeIndex:claim.exchangeIndex})]));
 }
 observe(q){
  const at=this.now();
  if(this.fired||!q||q.ticker!==this.claim.ticker||q.closeTime!==this.claim.closeTime||
     q.exchangeIndex!==this.claim.exchangeIndex||!Number.isSafeInteger(q.exchangeAt)||
     at-q.exchangeAt>MAX_SIGNAL_AGE_MS||q.exchangeAt-at>MAX_SIGNAL_AGE_MS||
     !Number.isSafeInteger(q.observedAt)||q.observedAt>at||at-q.observedAt>MAX_SIGNAL_AGE_MS||
     at>=Date.parse(q.closeTime)||at>=this.permit.expiresAt)return null;
  const rule=evidence(q,q,RULE_ID,10000-q.yesBid===ENTRY_UNITS);
  if(!rule)return null;
  this.fired=true;
  return {order:this.orders[rule.side],rule,sample:q};
 }
 async submit(attempt){
  const submitAt=this.now();
  // No GET, balance refresh, phone call, logging, database write, or retry
  // between this event and the one bounded IOC POST.
  const raw=await this.kalshi("POST","/portfolio/events/orders",attempt.order);
  const receipt=confirmedIOC(raw,attempt.order);
  const q=attempt.sample;
  return {order:attempt.order,receipt,rule:attempt.rule,closeTime:q.closeTime,
   exchangeIndex:q.exchangeIndex,limitUnits:ENTRY_UNITS,budgetCents:this.permit.budgetCents,
   equityCents:this.permit.equityCents,cashCents:this.permit.cashCents,
   exchangeCashCents:this.permit.exchangeCashCents,
   timing:{exchangeToServerMs:q.observedAt-q.exchangeAt,signalAgeAtSubmitMs:submitAt-q.observedAt,
     exchangeToSubmitMs:submitAt-q.exchangeAt,orderRoundTripMs:this.now()-submitAt,
     exchangeAt:q.exchangeAt,observedAt:q.observedAt,submitAt}};
 }
}
module.exports={prepareFastBtc,FastBtcEntry,MAX_SIGNAL_AGE_MS,armWindow};
