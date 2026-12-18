"use strict";
const crypto=require("node:crypto");
const {fixed}=require("./kalshi-pattern-execution");
function fail(code){throw Object.assign(Error(code),{status:409});}
const stableId=s=>crypto.createHash("sha256").update(s).digest("hex").slice(0,32);
// No new live order is possible through this function. Only recent, closed
// markets can be reviewed; never confuse a missing response with a no-fill.
async function reviewFastClaim(kalshi,ticker,now=Date.now()){
 if(typeof ticker!=="string"||!/^KXBTC15M-[A-Za-z0-9-]{1,100}$/.test(ticker))fail("FAST_REVIEW_INVALID_TICKER");
 const m=(await kalshi("GET","/markets/"+encodeURIComponent(ticker)))?.market;
 const close=Date.parse(m?.close_time);
 if(m?.ticker!==ticker||!Number.isFinite(close)||now-close<60000||now-close>86400000||
    !["settled","finalized"].includes(m.status))fail("FAST_REVIEW_WAIT_FOR_SETTLEMENT");
 if(!Number.isSafeInteger(m.exchange_index)||m.exchange_index<0)fail("FAST_REVIEW_INVALID_MARKET");
 // Legacy fast claims use pattern-entry:<ticker>; dead-zone (rule 95)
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
 if(filled.length){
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
 // Also require the account to be flat before declaring a safe restart.
 if((await require("./kalshi-pattern-gateway").accountPositions(kalshi)).length)fail("FAST_REVIEW_OPEN_POSITION");
 return {ticker,state:"NO_FILL"};
}
module.exports={reviewFastClaim};
