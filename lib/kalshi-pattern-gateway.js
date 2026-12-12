"use strict";
// The bridge supplies authenticated, server-signed observations and an injected Kalshi transport.
// No order may be retried automatically after an unknown response.
const crypto=require("node:crypto");
const {matchesEvidence,coinForTicker}=require("./kalshi-pattern-schedule");
const {executionLimit,orderPayload,conservativeBudget,directEntryLimit,confirmedIOC,reconcileFills,fixed,format}=require("./kalshi-pattern-execution");
function fail(message,status=409){throw Object.assign(new Error(message),{status});}
function requireFresh(q,now,limit=6000){
 if(!q||!Number.isSafeInteger(q.observedAt)||q.observedAt>now||now-q.observedAt>limit)fail("PATTERN_QUOTE_STALE");
}
function stableId(s){return crypto.createHash("sha256").update(s).digest("hex").slice(0,32);}
function signedCount(v){
 if(typeof v!=="string")fail("INVALID_POSITION");
 try{return v.startsWith("-")?-fixed(v.slice(1),2):fixed(v,2);}catch{fail("INVALID_POSITION");}
}
function bestBid(rows){
 if(!Array.isArray(rows)||!rows.length)return null;
 const levels=rows.filter(r=>Array.isArray(r)&&r.length===2&&fixed(r[1],2)>0).map(r=>fixed(r[0],4));
 const n=Math.max(...levels);return Number.isFinite(n)&&n>0&&n<10000?n:null;
}
function bookSample(book){
 const yesBid=bestBid(book?.yes_dollars),noBid=bestBid(book?.no_dollars);
 if(yesBid===null||noBid===null||yesBid+noBid>=10000)return null;
 return {yesBid,yesAsk:10000-noBid};
}
// Entry-only live snapshot: a resting bid supplies a real ask on the other
// outcome. 0/10000 are absence sentinels, never executable prices.
function liveBookSample(book){
 if(!book||typeof book!=="object"||Array.isArray(book))return {reason:"INVALID_BOOK_SCHEMA"};
 try{
  for(const rows of [book.yes_dollars,book.no_dollars]){
   if(rows==null)continue;
   if(!Array.isArray(rows)||rows.some(r=>!Array.isArray(r)||r.length!==2||
      fixed(r[0],4)<=0||fixed(r[0],4)>=10000||fixed(r[1],2)<0))
    return {reason:"INVALID_BOOK_SCHEMA"};
  }
  const yesBid=bestBid(book.yes_dollars),noBid=bestBid(book.no_dollars);
  if(yesBid===null&&noBid===null)return {reason:"NO_EXECUTABLE_ASK"};
  if(yesBid!==null&&noBid!==null&&yesBid+noBid>=10000)return {reason:"CROSSED_BOOK"};
  return {quote:{yesBid:yesBid??0,yesAsk:noBid===null?10000:10000-noBid}};
 }catch{return {reason:"INVALID_BOOK_SCHEMA"};}
}
// A held side can have a real bid even when the opposite book is empty.
// Boundary values represent an absent opposite bid, not an observed executable price.
// These observations are signed as exit-only proofs by the route.
function exitBookSample(book,side){
 if(side!=="YES"&&side!=="NO")return null;
 const bid=bestBid(side==="YES"?book?.yes_dollars:book?.no_dollars);
 if(bid===null)return null;
 return side==="YES"?{yesBid:bid,yesAsk:10000}:{yesBid:0,yesAsk:10000-bid};
}
async function accountPositions(kalshi){
 const p=await kalshi("GET","/portfolio/positions?count_filter=position&limit=1000");
 if(!Array.isArray(p.market_positions)||p.cursor)fail("POSITIONS_INCOMPLETE",503);
 return p.market_positions.filter(x=>signedCount(x.position_fp)!==0);
}
async function submit(kalshi,order){
 const response=await kalshi("POST","/portfolio/events/orders",order);
 try{return confirmedIOC(response,order);}catch{fail("PATTERN_ORDER_UNCERTAIN",502);}
}
async function readFills(kalshi,orderId,exchangeIndex){
 const rows=[];let cursor="";
 for(let i=0;i<20;i++){
  const path="/portfolio/fills?order_id="+encodeURIComponent(orderId)+"&limit=1000"+(Number.isSafeInteger(exchangeIndex)?"&exchange_index="+exchangeIndex:"")+(cursor?"&cursor="+encodeURIComponent(cursor):"");
  const page=await kalshi("GET",path);
  if(!Array.isArray(page.fills))fail("PATTERN_FILLS_INCOMPLETE",503);
  rows.push(...page.fills);cursor=page.cursor||"";
  if(!cursor)return rows;
 }
 fail("PATTERN_FILLS_INCOMPLETE",503);
}
// A buy limit cannot enforce a minimum fill price. Check the actual book
// after all risk reads, immediately before the write. No retry or lower-price
// purchase is authorized by this check.
async function validateDirectEntry(kalshi,entry,rule,limitUnits,now){
 const started=now(),close=Date.parse(entry.closeTime);
 const adaptive=rule.id===require("./kalshi-adaptive-btc").RULE_ID;
 const maxAge=adaptive?6000:1500;
 requireFresh(entry,started,maxAge);
 if(started>=close)fail("PATTERN_QUOTE_STALE");
 const result=await kalshi("GET","/markets/orderbooks?"+new URLSearchParams({tickers:entry.ticker}).toString());
 const ended=now();
 if(ended-started>(adaptive?2000:500)||ended>=close)fail("PATTERN_QUOTE_STALE");
 requireFresh(entry,ended,maxAge);
 const rows=Array.isArray(result?.orderbooks)?result.orderbooks.filter(x=>x.ticker===entry.ticker):[];
 if(rows.length!==1)fail("PATTERN_ENTRY_BOOK_UNAVAILABLE");
 const q=liveBookSample(rows[0].orderbook_fp).quote;
 if(!q)fail("PATTERN_ENTRY_BOOK_UNAVAILABLE");
 const ask=rule.side==="YES"?q.yesAsk:10000-q.yesBid;
 if(ask===10000)fail("PATTERN_ENTRY_BOOK_UNAVAILABLE");
 if(ask<(adaptive?Math.max(1,rule.limitUnits-200):rule.id===require("./kalshi-daily-btc").RULE_ID?5500:2000))fail("PATTERN_ENTRY_MOMENTUM_LOST");
 if(ask>limitUnits)fail("PATTERN_ENTRY_PRICE_MOVED");
 return {askUnits:ask,observedAt:ended,requestMs:ended-started,signalAgeMs:ended-entry.observedAt};
}
async function enter({kalshi,marketFunds,prior,entry,id,mirrored,anchorCents,wagerCents,requireFunded=false,now=Date.now}){
 const receivedAt=now();
 requireFresh(entry,receivedAt);
 const daily=require("./kalshi-daily-btc");
 const isDaily=id===daily.RULE_ID;
 const adaptive=require("./kalshi-adaptive-btc");
 const isAdaptive=id===adaptive.RULE_ID;
 const direct=isAdaptive||isDaily||id===require("./kalshi-60-live").RULE_ID;
 const rule=isAdaptive?adaptive.evidence(prior,entry,id,mirrored):isDaily?daily.dailyEvidence(entry,id,mirrored):direct?require("./kalshi-60-live").directEvidence(prior,entry,id,mirrored):matchesEvidence(prior,entry,id,mirrored);
 if(!rule)fail("PATTERN_NOT_MATCHED");
 // Independent read-only checks run concurrently; neither can be skipped.
 const [positions,funds]=await Promise.all([accountPositions(kalshi),marketFunds({exchange_index:entry.exchangeIndex})]);
 const riskCheckedAt=now();
 if(positions.length)fail("OPEN_POSITION_EXISTS");
 let limitUnits=isAdaptive?Math.min(9999,rule.limitUnits+200):direct?rule.limitUnits:executionLimit(rule.limitUnits,"BUY");
 const budget=conservativeBudget({...funds,anchorCents,wagerCents,openExposureCents:0,limitUnits,manual:direct,feeReserveUnits:direct?200:1000});
 if(budget.locked)fail("PATTERN_DRAWDOWN_LOCK");
 // Preserve the phone's existing fixed-wager cash eligibility rule, but apply it
 // to the real account balance immediately before the order, never a cached read.
 if(requireFunded&&!direct&&funds.cashCents<wagerCents)fail("PATTERN_BUDGET_UNAVAILABLE");
 // New clients prepare the budget ahead of entry. Never increase the existing cap
 // or assume cash arrived; recheck actual destination cash before every write.
 if(requireFunded&&funds.exchangeCashCents<require("./kalshi-pattern-funding").budgetFor(funds,anchorCents,wagerCents,direct))
  fail("PATTERN_FUNDING_REQUIRED");
 if(budget.maxCount<1)fail("PATTERN_BUDGET_UNAVAILABLE");
 if(direct&&!isAdaptive)limitUnits=directEntryLimit(rule.limitUnits,budget);
 if(isDaily)limitUnits=Math.min(limitUnits,rule.limitUnits+100,7500);
 requireFresh(entry,now());
 if(direct&&now()>=Date.parse(entry.closeTime))fail("PATTERN_QUOTE_STALE");
 // Request the entire permitted quantity in one IOC, not a reduced test order.
 // Kalshi can execute available liquidity through the limit and cancel the unfilled remainder.
 // One journaled entry per ticker; adaptive mode permits one bounded retry
 // only after a confirmed zero-fill IOC. An unknown response is never retried.
 let order=orderPayload({ticker:entry.ticker,side:rule.side,action:"BUY",
  count:format(budget.maxCount*100,2),limit:format(limitUnits,4),
  clientId:stableId("pattern-entry:"+entry.ticker),exchangeIndex:entry.exchangeIndex});
 const preflight=direct?await validateDirectEntry(kalshi,entry,rule,limitUnits,now):null;
 const submitAt=now();
 let receipt=await submit(kalshi,order);
 let attempts=1,firstZeroOrderId=null,retrySkipped=null;
 if(isAdaptive&&fixed(receipt.filled,2)===0&&now()-entry.observedAt<=4000){
  firstZeroOrderId=receipt.orderId;
  // These are read-only rechecks. If they fail, the first zero fill is definitive.
  let retryReady=false;
  try{
   const [retryPositions,retryFunds]=await Promise.all([accountPositions(kalshi),marketFunds({exchange_index:entry.exchangeIndex})]);
   const cap=conservativeBudget({...retryFunds,anchorCents,wagerCents,openExposureCents:0,limitUnits,manual:true,feeReserveUnits:200});
   if(retryPositions.length||cap.locked||cap.maxCount<budget.maxCount)fail("PATTERN_RETRY_RISK_CHANGED");
   await validateDirectEntry(kalshi,entry,rule,limitUnits,now);
   retryReady=now()-entry.observedAt<=4000&&now()<Date.parse(entry.closeTime);
  }catch(e){retrySkipped=e.message||"RETRY_READ_FAILED";}
  if(retryReady){
   order={...order,client_order_id:stableId("pattern-entry-retry:"+entry.ticker)};
   attempts=2;
   // Never catch an ambiguous write here and pretend the market is flat.
   receipt=await submit(kalshi,order);
  }
 }
 const timing={riskMs:riskCheckedAt-receivedAt,preflightMs:submitAt-riskCheckedAt,signalAgeAtSubmitMs:submitAt-entry.observedAt,orderRoundTripMs:now()-submitAt,attempts,firstZeroOrderId,retrySkipped};
 return {order,receipt,rule,closeTime:entry.closeTime,exchangeIndex:entry.exchangeIndex,limitUnits,budgetCents:budget.budgetCents,equityCents:funds.equityCents,cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents,preflight,timing};
}
async function exit({kalshi,position,quote,attempt,now=Date.now}){
 requireFresh(quote,now());
 if(!position||!coinForTicker(position.order.ticker)||position.order.reduce_only||
  quote.ticker!==position.order.ticker||quote.closeTime!==position.closeTime||quote.exchangeIndex!==position.exchangeIndex||
  !Number.isSafeInteger(attempt)||attempt<1||attempt>1000||!Number.isFinite(Date.parse(position.closeTime)))fail("INVALID_PATTERN_EXIT");
 if(now()>=Date.parse(position.closeTime))fail("PATTERN_MARKET_CLOSED");
 const positions=await accountPositions(kalshi);
 const held=positions.find(x=>x.ticker===quote.ticker&&x.exchange_index===position.exchangeIndex);
 if(!held)fail("PATTERN_POSITION_NOT_FOUND");
 const signed=signedCount(held.position_fp),side=position.rule.side;
 if((signed>0)!==(side==="YES")||Math.abs(signed)>fixed(position.receipt.filled,2))fail("PATTERN_POSITION_MISMATCH");
 const px=side==="YES"?quote.yesBid:10000-quote.yesAsk;
 if(!Number.isSafeInteger(px)||px<1||px>9999)fail("PATTERN_EXIT_NO_BID");
 requireFresh(quote,now());
 const order=orderPayload({ticker:quote.ticker,side,action:"SELL",count:format(Math.abs(signed),2),
  limit:format(position.rule.id===require("./kalshi-adaptive-btc").RULE_ID?Math.max(1,px-200):executionLimit(px,"SELL"),4),clientId:stableId("pattern-exit:"+position.receipt.orderId+":"+attempt),exchangeIndex:position.exchangeIndex});
 if(now()>=Date.parse(position.closeTime))fail("PATTERN_MARKET_CLOSED");
 const receipt=await submit(kalshi,order);
 return {order,receipt,rule:position.rule,closeTime:position.closeTime,exchangeIndex:position.exchangeIndex};
}
async function fills(kalshi,record){
 const rows=await readFills(kalshi,record.receipt.orderId,record.exchangeIndex);
 try{return reconcileFills(rows,record.order,record.receipt,record.rule.side);}
 catch(e){
  const reason=e.message;
  if(reason==="FILL_HISTORY_PENDING")fail("PATTERN_FILL_HISTORY_PENDING",409);
  const code=/^FILL_[A-Z_]+$/.test(reason)?reason:"FILL_SCHEMA_INVALID";
  console.warn("PATTERN_FILL_VALIDATION",code);
  fail("PATTERN_"+code,409);
 }
}
// Read-only recovery of a known bot entry that settled without an exit.
// Refuse ambiguous account activity rather than fabricate a profit.
async function recoverSettledEntry(kalshi,{ticker,orderId,side}){
 if(!coinForTicker(ticker)||!["YES","NO"].includes(side)||
    typeof orderId!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(orderId))fail("INVALID_RECOVERY_REQUEST",400);
 const o=(await kalshi("GET","/portfolio/orders/"+encodeURIComponent(orderId))).order;
 if(!o||o.order_id!==orderId||o.ticker!==ticker||o.client_order_id!==stableId("pattern-entry:"+ticker)||
    o.book_side!==(side==="YES"?"bid":"ask")||!Number.isSafeInteger(o.exchange_index)||o.exchange_index<0)
     fail("RECOVERY_ORDER_MISMATCH");
 const count=fixed(o.fill_count_fp,2);
 if(count<=0||fixed(o.remaining_count_fp,2)!==0||!["executed","canceled"].includes(o.status))fail("RECOVERY_ORDER_NOT_FINAL");
 const order={ticker,side:o.book_side,price:o.yes_price_dollars,reduce_only:false,exchange_index:o.exchange_index};
 const receipt={orderId,filled:format(count,2)};
 const f=await fills(kalshi,{order,receipt,rule:{side},exchangeIndex:o.exchange_index});
 const page=await kalshi("GET","/portfolio/settlements?ticker="+encodeURIComponent(ticker)+"&exchange_index="+o.exchange_index+"&limit=100");
 if(!Array.isArray(page.settlements)||page.cursor)fail("RECOVERY_SETTLEMENT_PENDING");
 const records=page.settlements.filter(s=>s.ticker===ticker&&s.exchange_index===o.exchange_index);
 if(records.length!==1)fail("RECOVERY_SETTLEMENT_PENDING");
 const s=records[0];
 const own=side==="YES"?"yes":"no",other=own==="yes"?"no":"yes";
 if(!["yes","no"].includes(s.market_result)||fixed(s[own+"_count_fp"],2)!==count||
    fixed(s[other+"_count_fp"],2)!==0||
    fixed(s[own+"_total_cost_dollars"],6)!==f.notionalMicros||
    fixed(s.fee_cost,6)!==f.feeMicros)fail("RECOVERY_SETTLEMENT_MISMATCH");
 const revenue=fixed(s.revenue_dollars,6);
 if(revenue!==(s.market_result===own?count*10000:0))fail("RECOVERY_REVENUE_MISMATCH");
 const settledAt=Date.parse(s.settled_time);
 if(!Number.isFinite(settledAt))fail("RECOVERY_SETTLEMENT_TIME_INVALID");
 return {...f,orderId,ticker,revenueMicros:revenue,settledAt};
}
module.exports={bookSample,liveBookSample,exitBookSample,enter,exit,fills,accountPositions,recoverSettledEntry};
