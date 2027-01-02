"use strict";
const crypto=require("node:crypto");
const {fixed}=require("./kalshi-pattern-execution");
function fail(code){throw Object.assign(Error(code),{status:409});}
const stableId=s=>crypto.createHash("sha256").update(s).digest("hex").slice(0,32);
// No new live order is possible through this function. Closed markets
// get the settlement review below. A still-live market gets the restart
// review (Andrew 2027-01-02: STOP then START must restart in the CURRENT
// market, not wait for the next one): prove from the exchange whether
// this claim already ordered, so the phone can re-arm the same market
// with the newly chosen stake only when no order exists yet, adopt an
// open position instead of duplicating it, and never re-buy a market
// that already traded. Never confuse a missing response with no order.
async function reviewFastClaim(kalshi,ticker,now=Date.now()){
 if(typeof ticker!=="string"||!/^KXBTC15M-[A-Za-z0-9-]{1,100}$/.test(ticker))fail("FAST_REVIEW_INVALID_TICKER");
 const m=(await kalshi("GET","/markets/"+encodeURIComponent(ticker)))?.market;
 const close=Date.parse(m?.close_time);
 if(m?.ticker!==ticker||!Number.isFinite(close))fail("FAST_REVIEW_WAIT_FOR_SETTLEMENT");
 if(!Number.isSafeInteger(m.exchange_index)||m.exchange_index<0)fail("FAST_REVIEW_INVALID_MARKET");
 const live=["active","open"].includes(m.status)&&now>=close-900000&&now<close;
 if(!live&&(now-close<60000||now-close>86400000||
    !["settled","finalized"].includes(m.status)))fail("FAST_REVIEW_WAIT_FOR_SETTLEMENT");
 // Legacy fast claims use pattern-entry:<ticker>; slow-bulk (rule 96)
 // claims buy under deadzone-entry:<ticker>:<cycle> (cycles 1..1000, as
 // in kalshi-deadzone-recovery). Searching only the legacy id declared a
 // filled dead-zone buy lost before its receipt a NO_FILL and cleared
 // the lock over a real position.
 const wanted=new Map([[stableId("pattern-entry:"+ticker),0]]);
 for(let cycle=1;cycle<=1000;cycle++)wanted.set(stableId(`deadzone-entry:${ticker}:${cycle}`),cycle);
 let cursor="",matches=[],complete=false;
 for(let i=0;i<20;i++){
  const qs=new URLSearchParams({ticker,exchange_index:String(m.exchange_index),limit:"100"});
  if(cursor)qs.set("cursor",cursor);
  const r=await kalshi("GET","/portfolio/orders?"+qs.toString());
  if(!Array.isArray(r?.orders)||typeof r.cursor!=="string")fail("FAST_REVIEW_ORDER_HISTORY_INCOMPLETE");
  if(r.orders.some(o=>o.ticker!==ticker||typeof o.client_order_id!=="string"))fail("FAST_REVIEW_ORDER_HISTORY_MISMATCH");
  for(const o of r.orders)if(wanted.has(o.client_order_id))
   matches.push({...o,cycle:wanted.get(o.client_order_id)});
  cursor=r.cursor;if(!cursor){complete=true;break;}
 }
 if(!complete)fail("FAST_REVIEW_ORDER_HISTORY_INCOMPLETE");
 // One order per client id: a duplicate means history cannot be trusted
 // to say which order (if any) filled.
 if(new Set(matches.map(o=>o.client_order_id)).size!==matches.length)
  fail("FAST_REVIEW_ORDER_HISTORY_INCOMPLETE");
 const filled=[];
 for(const o of matches){
  if(!["executed","canceled"].includes(o.status)||fixed(o.remaining_count_fp,2)!==0)fail("FAST_REVIEW_ORDER_UNRESOLVED");
  if(fixed(o.fill_count_fp,2)>0)filled.push(o);
 }
 if(filled.length&&!live){
  // All filled buys must be the same side; attach the earliest dead-zone
  // cycle (recovery aggregates every cycle and needs one real buy order
  // as its anchor), falling back to the legacy pattern order.
  filled.sort((a,b)=>(a.cycle===0?1001:a.cycle)-(b.cycle===0?1001:b.cycle));
  const sides=new Set(filled.map(o=>o.book_side));
  if(sides.size!==1||!["bid","ask"].includes(filled[0].book_side)||
     typeof filled[0].order_id!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(filled[0].order_id))
   fail("FAST_REVIEW_ORDER_HISTORY_MISMATCH");
  const o=filled[0];
  return {ticker,state:"ORDER_EXISTS",orderId:o.order_id,side:o.book_side==="bid"?"YES":"NO"};
 }
 const positions=await require("./kalshi-pattern-gateway").accountPositions(kalshi,now);
 if(live){
  // Restart review of the current market. An open position anywhere
  // else still blocks; this market's own position is adopted, never
  // duplicated; a filled-then-sold market is never re-bought.
  if(positions.some(p=>p.ticker!==ticker))fail("FAST_REVIEW_OPEN_POSITION");
  const own=positions.filter(p=>p.ticker===ticker);
  if(own.length>1)fail("FAST_REVIEW_ORDER_HISTORY_MISMATCH");
  if(!filled.length){
   if(own.length)fail("FAST_REVIEW_OPEN_POSITION"); // position with no bot order: manual/unknown, never trade over it
   return {ticker,state:"NO_ORDER_YET"};
  }
  filled.sort((a,b)=>(a.cycle===0?1001:a.cycle)-(b.cycle===0?1001:b.cycle));
  const sides=new Set(filled.map(o=>o.book_side));
  if(sides.size!==1||!["bid","ask"].includes(filled[0].book_side)||
     typeof filled[0].order_id!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(filled[0].order_id))
   fail("FAST_REVIEW_ORDER_HISTORY_MISMATCH");
  const o=filled[0],side=o.book_side==="bid"?"YES":"NO";
  if(own.length){
   const signed=String(own[0].position_fp);
   if((side==="YES")===signed.startsWith("-"))fail("FAST_REVIEW_ORDER_HISTORY_MISMATCH");
   return {ticker,state:"POSITION_OPEN",orderId:o.order_id,side};
  }
  return {ticker,state:"ALREADY_TRADED",orderId:o.order_id,side};
 }
 // Also require the account to be flat before declaring a safe restart.
 if(positions.length)fail("FAST_REVIEW_OPEN_POSITION");
 return {ticker,state:"NO_FILL"};
}
module.exports={reviewFastClaim,adoptLivePosition};
// Live adoption (2026-12-20 14:30): a server-arm buy filled but its
// fast_result frame was lost when the phone closed the armed stream
// mid-submit; ledger stayed flat, later cross rejected
// OPEN_POSITION_EXISTS, and the real -5 NO position was stood down to
// settlement. Rebuild the signed receipt record from the actual filled
// deadzone-entry order + live position so the phone can adopt it and
// arm the sell. Read-only: no order is placed here. Refuse anything
// ambiguous (other positions, qty/side mismatch, mixed sides).
async function adoptLivePosition(kalshi,ticker,now=Date.now()){
 if(typeof ticker!=="string"||!/^KXBTC15M-[A-Za-z0-9-]{1,100}$/.test(ticker))fail("ADOPT_INVALID_TICKER");
 const m=(await kalshi("GET","/markets/"+encodeURIComponent(ticker)))?.market;
 const close=Date.parse(m?.close_time);
 if(m?.ticker!==ticker||!Number.isFinite(close)||now>=close||now<close-900000||
    !["active","open"].includes(m.status))fail("ADOPT_MARKET_NOT_LIVE");
 if(!Number.isSafeInteger(m.exchange_index)||m.exchange_index<0)fail("ADOPT_INVALID_MARKET");
 const positions=await require("./kalshi-pattern-gateway").accountPositions(kalshi,now);
 if(positions.length!==1||positions[0].ticker!==ticker)fail("ADOPT_NO_POSITION");
 const signed=positions[0].position_fp;
 const qtyUnits=Math.abs(fixed(String(signed).replace("-",""),2));
 if(qtyUnits<1||qtyUnits>16000)fail("ADOPT_POSITION_QTY");
 const side=String(signed).startsWith("-")?"NO":"YES";
 const wanted=new Map([[stableId("pattern-entry:"+ticker),0]]);
 for(let cycle=1;cycle<=1000;cycle++)wanted.set(stableId(`deadzone-entry:${ticker}:${cycle}`),cycle);
 let cursor="",matches=[],complete=false;
 for(let i=0;i<20;i++){
  const qs=new URLSearchParams({ticker,exchange_index:String(m.exchange_index),limit:"100"});
  if(cursor)qs.set("cursor",cursor);
  const r=await kalshi("GET","/portfolio/orders?"+qs.toString());
  if(!Array.isArray(r?.orders)||typeof r.cursor!=="string")fail("ADOPT_HISTORY_INCOMPLETE");
  for(const o of r.orders)if(wanted.has(o.client_order_id))
   matches.push({...o,cycle:wanted.get(o.client_order_id)});
  cursor=r.cursor;if(!cursor){complete=true;break;}
 }
 if(!complete)fail("ADOPT_HISTORY_INCOMPLETE");
 if(new Set(matches.map(o=>o.client_order_id)).size!==matches.length)fail("ADOPT_HISTORY_INCOMPLETE");
 const filled=matches.filter(o=>["executed","canceled"].includes(o.status)&&
   fixed(o.remaining_count_fp,2)===0&&fixed(o.fill_count_fp,2)>0);
 if(!filled.length)fail("ADOPT_NO_FILLED_ORDER");
 if(new Set(filled.map(o=>o.book_side)).size!==1)fail("ADOPT_HISTORY_MISMATCH");
 filled.sort((a,b)=>b.cycle-a.cycle);
 const o=filled[0];
 if(o.book_side!==(side==="YES"?"bid":"ask")||fixed(o.fill_count_fp,2)!==qtyUnits||
    typeof o.order_id!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(o.order_id)||
    typeof o.yes_price_dollars!=="string")fail("ADOPT_POSITION_MISMATCH");
 const {format}=require("./kalshi-pattern-execution");
 const qty=format(qtyUnits,2);
 return {ticker,side,cycle:Math.max(1,o.cycle),quantity:qty,
  record:{order:{ticker,client_order_id:o.client_order_id,side:o.book_side,
    count:qty,price:o.yes_price_dollars,reduce_only:false,exchange_index:m.exchange_index},
   receipt:{orderId:o.order_id,filled:qty,remaining:"0.00",requested:qty},
   rule:{id:require("./kalshi-deadzone").RULE_ID,side,mirrored:side==="NO"},
   closeTime:m.close_time,exchangeIndex:m.exchange_index,limitUnits:9900}};
}
