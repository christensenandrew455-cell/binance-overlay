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
 let levels;
 try{levels=rows.filter(r=>Array.isArray(r)&&r.length===2&&fixed(r[1],2)>0).map(r=>fixed(r[0],4));}
 catch{return null;} // malformed upstream level: no bid, never a 500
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
// KXBTC15M-26DEC181445-45 closes 2026-12-18 14:45 ET. A settled/expired
// market can keep a nonzero position_fp until payout posts; it must not
// block new entries as OPEN_POSITION_EXISTS (live 2026-12-18: flat phone,
// server arm rejected every cross). Unknown tickers still count (safe).
function tickerCloseMs(ticker){
 const m=/^KXBTC15M-(\d{2})([A-Z]{3})(\d{2})(\d{2})(\d{2})-/.exec(ticker||"");
 if(!m)return null;
 const months={JAN:0,FEB:1,MAR:2,APR:3,MAY:4,JUN:5,JUL:6,AUG:7,SEP:8,OCT:9,NOV:10,DEC:11};
 if(!(m[2] in months))return null;
 const y=2000+ +m[1],mo=months[m[2]],d=+m[3],h=+m[4],mi=+m[5];
 // Resolve ET wall time to UTC via Intl offset at that date.
 let utc=Date.UTC(y,mo,d,h,mi);
 for(let i=0;i<2;i++){
  const parts=new Intl.DateTimeFormat("en-US",{timeZone:"America/New_York",hourCycle:"h23",
   year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit"})
   .formatToParts(new Date(utc)).reduce((a,x)=>(a[x.type]=x.value,a),{});
  const asUtc=Date.UTC(+parts.year,+parts.month-1,+parts.day,+parts.hour%24,+parts.minute);
  utc+=Date.UTC(y,mo,d,h,mi)-asUtc;
 }
 return utc;
}
async function accountPositions(kalshi,now=Date.now()){
 const p=await kalshi("GET","/portfolio/positions?count_filter=position&limit=1000");
 if(!Array.isArray(p?.market_positions)||p.cursor)fail("POSITIONS_INCOMPLETE",503);
 try{return p.market_positions.filter(x=>{
  if(signedCount(x?.position_fp)===0)return false;
  const close=tickerCloseMs(x?.ticker);
  return close===null||now<close+60000; // 1m grace for settlement posting
 });}
 catch{fail("POSITIONS_INCOMPLETE",503);}
}
// Verify an uncertain order POST by its idempotent client id before
// declaring the outcome unknown (live 2026-12-19 00:43: fast_unknown
// force-stopped flat). Complete pagination only; a found order returns
// its real receipt, a complete scan with no match is definite no-order.
async function verifyOrder(kalshi,order){
 let cursor="";
 for(let i=0;i<20;i++){
  const qs=new URLSearchParams({ticker:order.ticker,exchange_index:String(order.exchange_index),limit:"100"});
  if(cursor)qs.set("cursor",cursor);
  const page=await kalshi("GET","/portfolio/orders?"+qs.toString());
  if(!Array.isArray(page?.orders)||typeof page.cursor!=="string")fail("PATTERN_ORDER_UNCERTAIN",502);
  const found=page.orders.filter(o=>o.client_order_id===order.client_order_id);
  if(found.length>1)fail("PATTERN_ORDER_UNCERTAIN",502);
  if(found.length===1){
   const o=found[0];
   if(o.ticker!==order.ticker||typeof o.order_id!=="string"||!o.order_id||
      !["executed","canceled"].includes(o.status)||fixed(o.remaining_count_fp,2)!==0)
    fail("PATTERN_ORDER_UNCERTAIN",502);
   return {orderId:o.order_id,clientId:o.client_order_id,
     filled:format(fixed(o.fill_count_fp,2),2),remaining:"0.00",requested:order.count,verified:true};
  }
  cursor=page.cursor;if(!cursor)return null;
 }
 fail("PATTERN_ORDER_UNCERTAIN",502);
}
async function submit(kalshi,order){
 let response;
 try{response=await kalshi("POST","/portfolio/events/orders",order);}
 catch(e){
  // A definite upstream rejection (or a pre-send config failure) is safe
  // to report as not placed. A timeout/network/5xx outcome is unknown:
  // verify by client id (twice, history can lag) before giving up.
  if(/^KALSHI_ORDER_REJECTED_/.test(e?.message||"")||
     ["KALSHI_RATE_LIMITED","KALSHI_NOT_CONFIGURED","KALSHI_PRIVATE_KEY_FORMAT_INVALID"].includes(e?.message))throw e;
  for(let i=0;i<2;i++){
   try{const found=await verifyOrder(kalshi,order);if(found)return found;}
   catch{/* verification itself failed; outcome still unknown */}
   if(i===0)await new Promise(r=>setTimeout(r,750));
  }
  fail("PATTERN_ORDER_UNCERTAIN",502);
 }
 try{return confirmedIOC(response,order);}catch{
  try{const found=await verifyOrder(kalshi,order);if(found)return found;}catch{}
  fail("PATTERN_ORDER_UNCERTAIN",502);
 }
}
async function readFills(kalshi,orderId,exchangeIndex){
 const rows=[];let cursor="";
 for(let i=0;i<20;i++){
  const path="/portfolio/fills?order_id="+encodeURIComponent(orderId)+"&limit=1000"+(Number.isSafeInteger(exchangeIndex)?"&exchange_index="+exchangeIndex:"")+(cursor?"&cursor="+encodeURIComponent(cursor):"");
  const page=await kalshi("GET",path);
  if(!Array.isArray(page?.fills))fail("PATTERN_FILLS_INCOMPLETE",503);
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
 const adaptive=rule.id===require("./kalshi-deadzone").RULE_ID;
 const maxAge=6000;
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
 if(ask<(rule.triggerUnits??rule.limitUnits))fail("PATTERN_ENTRY_MOMENTUM_LOST");
 if(ask>limitUnits)fail("PATTERN_ENTRY_PRICE_MOVED");
 return {askUnits:ask,observedAt:ended,requestMs:ended-started,signalAgeMs:ended-entry.observedAt};
}
async function enter({kalshi,marketFunds,hitPrior,hit,prior,entry,id,mirrored,markUnits,cycle,percent,mode,lastLe30AtMs,cross40AtMs,anchorCents,wagerCents,requireFunded=false,now=Date.now}){
 const receivedAt=now();
 if(!entry||!Number.isSafeInteger(entry.observedAt))fail("PATTERN_NOT_MATCHED_QUOTE_SHAPE");
 requireFresh(entry,receivedAt);
 const dz=require("./kalshi-deadzone");
 const isAdaptive=id===dz.RULE_ID; // slow-bulk is the only live entry
 const direct=isAdaptive;
 const checked=isAdaptive?dz.evidenceWithReason(hitPrior,hit,prior,entry,{id,mirrored,markUnits,cycle,percent,mode,lastLe30AtMs,cross40AtMs}):{reason:"RULE"};
 const rule=checked.rule??null;
 if(!rule){
  // Diagnosable rejection: signed-quote asks/times only, no secrets.
  const side=mirrored?"NO":"YES";
  const brief=q=>q&&Number.isSafeInteger(q.observedAt)?{at:q.observedAt,seq:q.streamSeq??null,
   ask:dz.valid(q)?dz.ask(q,side):null}:null;
  console.warn("SLOWBULK_EVIDENCE_REJECTED",JSON.stringify({reason:checked.reason,side,markUnits,cycle,percent,
   hitPrior:brief(hitPrior),hit:brief(hit),prior:brief(prior),entry:brief(entry)}));
  fail("PATTERN_NOT_MATCHED_"+checked.reason);
 }
 if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
    !Number.isSafeInteger(wagerCents)||wagerCents<0)fail("PATTERN_INVALID_RISK_PARAMS");
 // BTC85 has a fixed 85c cap known before account reads. Fetch its book in
 // parallel with positions and funds rather than adding another network round trip.
 // If the risk reads outlast the book, revalidate it before submitting.
 const [positions,funds,earlyBook]=await Promise.all([
  accountPositions(kalshi),marketFunds({exchange_index:entry.exchangeIndex}),
  isAdaptive?validateDirectEntry(kalshi,entry,rule,dz.NO_LIMIT_UNITS,now):Promise.resolve(null)
 ]);
 const riskCheckedAt=now();
 if(positions.length)fail("OPEN_POSITION_EXISTS");
 let limitUnits=dz.NO_LIMIT_UNITS; // NO buy limit (Andrew 2026-12-22): fills wherever ask is
 let budget;
 // Sizing reference is buy-line+2c: trigger + 200 fee-reserve units.
 try{budget=conservativeBudget({...funds,anchorCents,wagerCents:Math.min(wagerCents,dz.stake(funds.equityCents,percent)),openExposureCents:0,limitUnits:rule.triggerUnits,manual:true,feeReserveUnits:200});}
 catch{fail("PATTERN_INVALID_RISK_STATE",503);} // malformed upstream funds, not a 500
 budget.maxCount=Math.min(dz.MAX_CONTRACTS,budget.maxCount);
 if(budget.locked)fail("PATTERN_DRAWDOWN_LOCK");
 // Preserve the phone's existing fixed-wager cash eligibility rule, but apply it
 // to the real account balance immediately before the order, never a cached read.
 if(requireFunded&&!direct&&funds.cashCents<wagerCents)fail("PATTERN_BUDGET_UNAVAILABLE");
 // New clients prepare the budget ahead of entry. Never increase the existing cap
 // or assume cash arrived; recheck actual destination cash before every write.
 if(requireFunded&&funds.exchangeCashCents<require("./kalshi-pattern-funding").budgetFor(funds,anchorCents,Math.min(wagerCents,dz.stake(funds.equityCents,percent)),true))
  fail("PATTERN_FUNDING_REQUIRED");
 if(budget.maxCount<1)fail("PATTERN_BUDGET_UNAVAILABLE");
 requireFresh(entry,now());
 if(direct&&now()>=Date.parse(entry.closeTime))fail("PATTERN_QUOTE_STALE");
 // Request the entire permitted quantity in one IOC, not a reduced test order.
 // Kalshi can execute available liquidity through the limit and cancel the unfilled remainder.
 // One attempt per ticker, irrespective of rule or mirror. A network timeout is unknown.
 const order=orderPayload({ticker:entry.ticker,side:rule.side,action:"BUY",
  count:format(budget.maxCount*100,2),limit:format(limitUnits,4),
  clientId:stableId(`deadzone-entry:${entry.ticker}:${cycle}`),exchangeIndex:entry.exchangeIndex});
 const preflight=direct?(earlyBook&&now()-earlyBook.observedAt<=250
  ?earlyBook:await validateDirectEntry(kalshi,entry,rule,limitUnits,now)):null;
 const submitAt=now();
 const receipt=await submit(kalshi,order);
 const timing={riskMs:riskCheckedAt-receivedAt,preflightMs:submitAt-riskCheckedAt,signalAgeAtSubmitMs:submitAt-entry.observedAt,orderRoundTripMs:now()-submitAt};
 return {order,receipt,rule,hitAtMs:rule.hitAtMs,lastLe30AtMs:rule.lastLe30AtMs,cross40AtMs:rule.cross40AtMs,dt30Ms:rule.dt30Ms,eligible:true,strategyVersion:dz.VERSION,closeTime:entry.closeTime,exchangeIndex:entry.exchangeIndex,limitUnits,peakUnits:dz.ask(entry,rule.side),fillUnits:dz.ask(entry,rule.side),fillLog:{triggerAskUnits:dz.ask(entry,rule.side),triggerUnits:rule.triggerUnits,limitUnits,filled:receipt.filled,zeroFill:receipt.filled==="0.00"},budgetCents:budget.budgetCents,equityCents:funds.equityCents,cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents,preflight,timing};
}
async function exit({kalshi,position,quote,attempt,now=Date.now,floorUnits=null}){
 if(!quote||!Number.isSafeInteger(quote.observedAt)||
  !Number.isSafeInteger(quote.yesBid)||!Number.isSafeInteger(quote.yesAsk)||
  quote.yesBid<0||quote.yesAsk>10000||quote.yesBid>quote.yesAsk||
  !position?.order||!position.rule||!["YES","NO"].includes(position.rule.side)||
  !coinForTicker(position.order.ticker)||position.order.reduce_only||
  quote.ticker!==position.order.ticker||quote.closeTime!==position.closeTime||quote.exchangeIndex!==position.exchangeIndex||
  !Number.isSafeInteger(attempt)||attempt<1||attempt>1000||!Number.isFinite(Date.parse(position.closeTime)))fail("INVALID_PATTERN_EXIT");
 requireFresh(quote,now());
 if(now()>=Date.parse(position.closeTime))fail("PATTERN_MARKET_CLOSED");
 // Phone-side fallback path: positions and live-book reads are
 // independent; running them serially added a full round trip before
 // the order (live 11:41 fill-0s). Start both, await both.
 const slowbulkEarly=position.rule.id===require("./kalshi-deadzone").RULE_ID;
 const bookStarted=now();
 const bookPromise=slowbulkEarly?kalshi("GET","/markets/orderbooks?"+new URLSearchParams({tickers:quote.ticker}).toString()):null;
 bookPromise?.catch(()=>{}); // awaited below; avoid unhandled if positions throws first
 const positions=await accountPositions(kalshi);
 const held=positions.find(x=>x.ticker===quote.ticker&&x.exchange_index===position.exchangeIndex);
 if(!held)fail("PATTERN_POSITION_NOT_FOUND");
 const signed=signedCount(held.position_fp),side=position.rule.side;
 let filledQty;
 try{filledQty=fixed(position.receipt?.filled,2);}catch{fail("PATTERN_POSITION_MISMATCH");}
 if((signed>0)!==(side==="YES")||Math.abs(signed)>filledQty)fail("PATTERN_POSITION_MISMATCH");
 const px=side==="YES"?quote.yesBid:10000-quote.yesAsk;
 if(!Number.isSafeInteger(px)||px<1||px>9999)fail("PATTERN_EXIT_NO_BID");
 const slowbulk=position.rule.id===require("./kalshi-deadzone").RULE_ID;
 requireFresh(quote,now());
 if(slowbulk){
  // Slow-bulk line sells: re-check
  // the live book immediately before submitting so a vanished bid
  // does not consume the attempt; limit is executionLimit(bid).
  const started=bookStarted;
  const result=await bookPromise;
  const ended=now();
  if(ended>=Date.parse(position.closeTime))fail("PATTERN_MARKET_CLOSED");
  if(ended-started>2000)fail("PATTERN_QUOTE_STALE");
  requireFresh(quote,ended);
  const rows=Array.isArray(result?.orderbooks)?result.orderbooks.filter(x=>x.ticker===quote.ticker):[];
  if(rows.length!==1)fail("PATTERN_EXIT_BOOK_UNAVAILABLE",503);
  const q=exitBookSample(rows[0].orderbook_fp,side);
  if(!q)fail("PATTERN_EXIT_NO_BID");
  const liveBid=side==="YES"?q.yesBid:10000-q.yesAsk;
  if(liveBid<1||liveBid>9999)fail("PATTERN_EXIT_NO_BID");
 }
 const order=orderPayload({ticker:quote.ticker,side,action:"SELL",count:format(Math.abs(signed),2),
  limit:format(Math.max(executionLimit(px,"SELL"),Number.isSafeInteger(floorUnits)&&floorUnits>=100&&floorUnits<=9900?floorUnits:0),4),clientId:stableId(`deadzone-exit:${quote.ticker}:${attempt}`),exchangeIndex:position.exchangeIndex});
 if(now()>=Date.parse(position.closeTime))fail("PATTERN_MARKET_CLOSED");
 const receipt=await submit(kalshi,order);
 return {order,receipt,rule:position.rule,closeTime:position.closeTime,exchangeIndex:position.exchangeIndex};
}
async function fills(kalshi,record){
 if(!record?.order||!record.receipt?.orderId||!["YES","NO"].includes(record.rule?.side))
  fail("INVALID_PATTERN_RECEIPT",400);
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
module.exports={bookSample,liveBookSample,exitBookSample,enter,exit,fills,accountPositions,tickerCloseMs,recoverSettledEntry,submit,stableId,verifyOrder,readFills};
