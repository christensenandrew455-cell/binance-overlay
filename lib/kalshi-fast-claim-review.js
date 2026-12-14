"use strict";
const crypto=require("node:crypto");
const {fixed}=require("./kalshi-pattern-execution");
function fail(code){throw Object.assign(Error(code),{status:409});}
// No new live order is possible through this function. Only recent, closed
// markets can be reviewed; never confuse a missing response with a no-fill.
async function reviewFastClaim(kalshi,ticker,now=Date.now()){
 if(typeof ticker!=="string"||!/^KXBTC15M-[A-Za-z0-9-]{1,100}$/.test(ticker))fail("FAST_REVIEW_INVALID_TICKER");
 const m=(await kalshi("GET","/markets/"+encodeURIComponent(ticker)))?.market;
 const close=Date.parse(m?.close_time);
 if(m?.ticker!==ticker||!Number.isFinite(close)||now-close<60000||now-close>86400000||
    !["settled","finalized"].includes(m.status))fail("FAST_REVIEW_WAIT_FOR_SETTLEMENT");
 if(!Number.isSafeInteger(m.exchange_index)||m.exchange_index<0)fail("FAST_REVIEW_INVALID_MARKET");
 const clientId=crypto.createHash("sha256").update("pattern-entry:"+ticker).digest("hex").slice(0,32);
 let cursor="",matches=[],complete=false;
 for(let i=0;i<20;i++){
  const qs=new URLSearchParams({ticker,exchange_index:String(m.exchange_index),limit:"100"});
  if(cursor)qs.set("cursor",cursor);
  const r=await kalshi("GET","/portfolio/orders?"+qs.toString());
  if(!Array.isArray(r?.orders)||typeof r.cursor!=="string")fail("FAST_REVIEW_ORDER_HISTORY_INCOMPLETE");
  if(r.orders.some(o=>o.ticker!==ticker||typeof o.client_order_id!=="string"))fail("FAST_REVIEW_ORDER_HISTORY_MISMATCH");
  matches.push(...r.orders.filter(o=>o.client_order_id===clientId));
  cursor=r.cursor;if(!cursor){complete=true;break;}
 }
 if(!complete||matches.length>1)fail("FAST_REVIEW_ORDER_HISTORY_INCOMPLETE");
 const o=matches[0];
 if(o){
  if(!["executed","canceled"].includes(o.status)||fixed(o.remaining_count_fp,2)!==0)fail("FAST_REVIEW_ORDER_UNRESOLVED");
  if(fixed(o.fill_count_fp,2)>0){
   if(!["bid","ask"].includes(o.book_side)||typeof o.order_id!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(o.order_id))fail("FAST_REVIEW_ORDER_HISTORY_MISMATCH");
   return {ticker,state:"ORDER_EXISTS",orderId:o.order_id,side:o.book_side==="bid"?"YES":"NO"};
  }
 }
 // Also require the account to be flat before declaring a safe restart.
 if((await require("./kalshi-pattern-gateway").accountPositions(kalshi)).length)fail("FAST_REVIEW_OPEN_POSITION");
 return {ticker,state:"NO_FILL"};
}
module.exports={reviewFastClaim};
