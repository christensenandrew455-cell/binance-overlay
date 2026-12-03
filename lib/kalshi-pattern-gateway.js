"use strict";
// The bridge supplies authenticated, server-signed observations and an injected Kalshi transport.
// No order may be retried automatically after an unknown response.
const crypto=require("node:crypto");
const {matchesEvidence,coinForTicker}=require("./kalshi-pattern-schedule");
const {orderPayload,conservativeBudget,confirmedIOC,reconcileFills,fixed,format}=require("./kalshi-pattern-execution");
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
async function enter({kalshi,marketFunds,prior,entry,id,mirrored,anchorCents,wagerCents,now=Date.now}){
 requireFresh(entry,now());
 const rule=matchesEvidence(prior,entry,id,mirrored);
 if(!rule)fail("PATTERN_NOT_MATCHED");
 const positions=await accountPositions(kalshi);
 if(positions.length)fail("OPEN_POSITION_EXISTS");
 const funds=await marketFunds({exchange_index:entry.exchangeIndex});
 const budget=conservativeBudget({...funds,anchorCents,wagerCents,openExposureCents:0,limitUnits:rule.limitUnits});
 if(budget.locked)fail("PATTERN_DRAWDOWN_LOCK");
 if(budget.maxCount<1)fail("PATTERN_BUDGET_UNAVAILABLE");
 requireFresh(entry,now());
 // One attempt per ticker, irrespective of rule or mirror. A network timeout is unknown.
 const order=orderPayload({ticker:entry.ticker,side:rule.side,action:"BUY",
  count:format(budget.maxCount*100,2),limit:format(rule.limitUnits,4),
  clientId:stableId("pattern-entry:"+entry.ticker),exchangeIndex:entry.exchangeIndex});
 const receipt=await submit(kalshi,order);
 return {order,receipt,rule,closeTime:entry.closeTime,exchangeIndex:entry.exchangeIndex,budgetCents:budget.budgetCents,equityCents:funds.equityCents,cashCents:funds.cashCents,exchangeCashCents:funds.exchangeCashCents};
}
async function exit({kalshi,position,quote,attempt,now=Date.now}){
 requireFresh(quote,now());
 if(!position||!coinForTicker(position.order.ticker)||position.order.reduce_only||
  quote.ticker!==position.order.ticker||quote.closeTime!==position.closeTime||quote.exchangeIndex!==position.exchangeIndex||
  !Number.isSafeInteger(attempt)||attempt<1||attempt>1000||now()>=Date.parse(position.closeTime))fail("INVALID_PATTERN_EXIT");
 const positions=await accountPositions(kalshi);
 const held=positions.find(x=>x.ticker===quote.ticker&&x.exchange_index===position.exchangeIndex);
 if(!held)fail("PATTERN_POSITION_NOT_FOUND");
 const signed=signedCount(held.position_fp),side=position.rule.side;
 if((signed>0)!==(side==="YES")||Math.abs(signed)>fixed(position.receipt.filled,2))fail("PATTERN_POSITION_MISMATCH");
 const px=side==="YES"?quote.yesBid:10000-quote.yesAsk;
 requireFresh(quote,now());
 const order=orderPayload({ticker:quote.ticker,side,action:"SELL",count:format(Math.abs(signed),2),
  limit:format(px,4),clientId:stableId("pattern-exit:"+position.receipt.orderId+":"+attempt),exchangeIndex:position.exchangeIndex});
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
module.exports={bookSample,enter,exit,fills,accountPositions};
