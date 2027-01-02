"use strict";
// Aggregate recovery for dead-zone markets: many buy/sell cycles, one side.
// Client ids are deadzone-entry:<ticker>:<cycle> / deadzone-exit:<attempt>
// (phone sell) / deadzone-fast-exit:<ticker>:<cycle>:<attempt> (server
// sell trigger, kalshi-deadzone-sell-fast.js) hashed by stableId. Missing
// the fast-exit form made our own server sell look EXTERNAL and wedged
// settlement retrying every 20s (live 2026-12-18 17:00 market).
const crypto=require("node:crypto");
const {fixed,format,reconcileFills}=require("./kalshi-pattern-execution");
const stableId=s=>crypto.createHash("sha256").update(s).digest("hex").slice(0,32);
function fail(code){throw Object.assign(new Error(code),{status:409});}
// Schema-invalid fixed-point fields are a diagnosable 409 mismatch, not a
// bare INVALID_FIXED_POINT 500 the phone retries as a generic failure.
function fx(value,places,code){try{return fixed(value,places);}catch{fail(code);}}
async function allRows(kalshi,path,key,params){
 let cursor="",out=[];
 for(let i=0;i<20;i++){
  const qs=new URLSearchParams({...params,limit:"1000"});if(cursor)qs.set("cursor",cursor);
  const page=await kalshi("GET",path+"?"+qs.toString());
  if(!Array.isArray(page?.[key])||typeof page.cursor!=="string")fail("DEADZONE_HISTORY_INCOMPLETE");
  out.push(...page[key]);if(!page.cursor)return out;
  if(page.cursor===cursor)fail("DEADZONE_HISTORY_INCOMPLETE");cursor=page.cursor;
 }
 fail("DEADZONE_HISTORY_INCOMPLETE");
}
async function recoverDeadZone(kalshi,{ticker,orderId,side},now=Date.now()){
 if(!/^KXBTC15M-[A-Za-z0-9-]{1,100}$/.test(ticker||"")||!["YES","NO"].includes(side)||
    typeof orderId!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(orderId))fail("DEADZONE_RECOVERY_INVALID");
 const market=(await kalshi("GET","/markets/"+encodeURIComponent(ticker)))?.market,close=Date.parse(market?.close_time);
 if(market?.ticker!==ticker||!Number.isFinite(close)||now<close||!["settled","finalized"].includes(market.status)||
    !["yes","no"].includes(market.result)||!Number.isSafeInteger(market.exchange_index)||market.exchange_index<0)
  fail("DEADZONE_SETTLEMENT_PENDING");
 if(now-close<60000)fail("DEADZONE_SETTLEMENT_HISTORY_WAIT");
 const exchangeIndex=market.exchange_index,params={ticker,exchange_index:String(exchangeIndex),subaccount:"0"};
 const [orders,rows,settlements]=await Promise.all([
  allRows(kalshi,"/portfolio/orders","orders",params),allRows(kalshi,"/portfolio/fills","fills",params),
  allRows(kalshi,"/portfolio/settlements","settlements",params)]);
 const entryIds=new Set(),exitIds=new Set();
 for(let i=1;i<=1000;i++){entryIds.add(stableId(`deadzone-entry:${ticker}:${i}`));
  exitIds.add(stableId(`deadzone-exit:${ticker}:${i}`));}
 // Fast-exit attempt can reach 1000 (sell-arm bound); whitelisting only
 // 1..20 wedged settlement as EXTERNAL_ORDER. Match lazily against the
 // actual unknown client ids, cycles/attempts ascending, stop when all
 // matched (typical market resolves in the first few hundred hashes).
 const unknownIds=new Set(orders.map(o=>o.client_order_id)
   .filter(id=>typeof id==="string"&&!entryIds.has(id)&&!exitIds.has(id)));
 for(let i=1;i<=1000&&unknownIds.size;i++)for(let a=1;a<=1000&&unknownIds.size;a++){
   const id=stableId(`deadzone-fast-exit:${ticker}:${i}:${a}`);
   if(unknownIds.has(id)){exitIds.add(id);unknownIds.delete(id);}
 }
 let buyQty=0,sellQty=0,buyCost=0,sellProceeds=0,fee=0,firstBuy=null;
 const accounted=new Set(),fillIds=new Set();
 for(const o of orders){
  if(o.ticker!==ticker||o.exchange_index!==exchangeIndex||(o.subaccount_number!=null&&o.subaccount_number!==0)||
     typeof o.order_id!=="string"||accounted.has(o.order_id)||!["executed","canceled"].includes(o.status)||
     fx(o.remaining_count_fp,2,"DEADZONE_ORDER_HISTORY_MISMATCH")!==0)fail("DEADZONE_ORDER_HISTORY_MISMATCH");
  const isBuy=entryIds.has(o.client_order_id),isSell=exitIds.has(o.client_order_id);
  if(!isBuy&&!isSell){if(fx(o.fill_count_fp,2,"DEADZONE_ORDER_HISTORY_MISMATCH")!==0)fail("DEADZONE_EXTERNAL_ORDER");continue;}
  accounted.add(o.order_id);
  const expected=isBuy?(side==="YES"?"bid":"ask"):(side==="YES"?"ask":"bid");
  if(o.book_side!==expected)fail("DEADZONE_ORDER_IDENTITY_MISMATCH");
  const px=side==="YES"?fx(o.yes_price_dollars,4,"DEADZONE_ORDER_IDENTITY_MISMATCH"):10000-fx(o.yes_price_dollars,4,"DEADZONE_ORDER_IDENTITY_MISMATCH");
  const qty=fx(o.fill_count_fp,2,"DEADZONE_ORDER_HISTORY_MISMATCH"),requested=fx(o.initial_count_fp,2,"DEADZONE_ORDER_HISTORY_MISMATCH");
  // No buy limit (Andrew 2026-12-22): buy order price 99c, fills
  // wherever ask was; trail sells below 100c, sanity cap 10000 contracts (live 2027-01-01: 193-contract full-mode buy wedged on old 160 cap). Old
  // 47c/40c/100 bounds wedged settlement forever (live 2026-12-20 409s).
  if(qty>requested||requested>1000000||px<=0||px>=10000||(isBuy&&px>9900))fail("DEADZONE_ORDER_LIMIT_MISMATCH");
  const own=rows.filter(r=>r.order_id===o.order_id);
  for(const r of own){
   if(fillIds.has(r.fill_id)||(r.subaccount_number!=null&&r.subaccount_number!==0))fail("DEADZONE_FILL_IDENTITY_MISMATCH");
   fillIds.add(r.fill_id);
  }
  let info;
  try{info=reconcileFills(own,{ticker,side:expected,price:o.yes_price_dollars,reduce_only:isSell,exchange_index:exchangeIndex},
    {orderId:o.order_id,filled:format(qty,2)},side);}
  catch(e){fail(/^FILL_[A-Z_]+$/.test(e.message)?"DEADZONE_"+e.message:"DEADZONE_FILL_INVALID");}
  fee+=info.feeMicros;
  if(isBuy){buyQty+=qty;buyCost+=info.notionalMicros;if(o.order_id===orderId)firstBuy=o;}
  else{sellQty+=qty;sellProceeds+=info.notionalMicros;}
 }
 if(rows.some(r=>!accounted.has(r.order_id)))fail("DEADZONE_EXTERNAL_FILL");
 if(!firstBuy||!buyQty||sellQty>buyQty)fail("DEADZONE_STAGE_QUANTITY_MISMATCH");
 const remaining=buyQty-sellQty;
 const settlementMicros=market.result===side.toLowerCase()?remaining*10000:0;
 const actual=settlements.filter(s=>s.ticker===ticker&&s.exchange_index===exchangeIndex);
 if(actual.length!==settlements.length||actual.length>1)fail("DEADZONE_SETTLEMENT_MISMATCH");
 let settledAt=Date.parse(market.settlement_ts);
 if(actual.length===1){
  const s=actual[0];
  if(s.market_result!==market.result||fx(s.revenue_dollars,6,"DEADZONE_SETTLEMENT_MISMATCH")!==settlementMicros||fx(s.fee_cost,6,"DEADZONE_SETTLEMENT_MISMATCH")>fee)
   fail("DEADZONE_SETTLEMENT_MISMATCH");
  settledAt=Date.parse(s.settled_time);
 }else{
  if(remaining||now-close<60000)fail("DEADZONE_SETTLEMENT_PENDING");
  if(!Number.isFinite(settledAt))settledAt=close;
 }
 if(!Number.isFinite(settledAt)||settledAt<close||settledAt>now)fail("DEADZONE_SETTLEMENT_TIME_INVALID");
 return {ticker,orderId,quantity:format(buyQty,2),notionalMicros:buyCost,feeMicros:fee,
  revenueMicros:sellProceeds+settlementMicros,saleMicros:sellProceeds,settlementMicros,settledAt,
  exitQuantity:format(sellQty,2),reentryQuantity:"0.00",stopOrderId:null,reentryOrderId:null};
}
module.exports={recoverDeadZone,stableId};
