"use strict";
const crypto=require("node:crypto");
const {fixed,format,orderPayload,confirmedIOC,reconcileFills}=require("./kalshi-pattern-execution");
const {ALLOCATION_PERCENT}=require("./kalshi-adaptive-btc");
const VERSION="btc85-50-at-45s-opposite80-v1",STOP_LEFT_MS=45000,GRACE_MS=1000;
const id=(kind,ticker)=>crypto.createHash("sha256").update(kind+":"+ticker).digest("hex").slice(0,32);
const opposite=s=>s==="YES"?"NO":"YES";
const feeReserve=q=>Math.ceil(q*200/10000)*10000;
class ManagedBtcCycle{
 constructor({claim,permit,kalshi,now=Date.now}){
  Object.assign(this,{claim,permit,kalshi,now});this.close=Date.parse(claim.closeTime);
  this.checkpoint=this.close-STOP_LEFT_MS;this.phase="AWAIT_ENTRY";this.qty=0;
 }
 acceptInitial(r){
  if(this.phase!=="AWAIT_ENTRY"||r.order.ticker!==this.claim.ticker||!["YES","NO"].includes(r.rule.side))throw Error("MANAGED_ENTRY_MISMATCH");
  this.side=r.rule.side;this.qty=fixed(r.receipt.filled,2);
  if(this.qty>this.permit.count*100)throw Error("MANAGED_ENTRY_MISMATCH");
  this.phase=!this.qty?"NO_ENTRY":this.now()>this.checkpoint?"HOLD_LATE_ENTRY":"CHECKPOINT";
 }
 fresh(q){
  const n=this.now();
  return q&&q.ticker===this.claim.ticker&&q.closeTime===this.claim.closeTime&&q.exchangeIndex===this.claim.exchangeIndex&&
    n<this.close&&n<this.permit.expiresAt&&Number.isSafeInteger(q.observedAt)&&Number.isSafeInteger(q.exchangeAt)&&
    q.observedAt<=n&&n-q.observedAt<=250&&Math.abs(n-q.exchangeAt)<=250&&
    Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&q.yesBid>=0&&q.yesAsk<=10000&&q.yesBid<q.yesAsk;
 }
 expireCheckpoint(){
  if(this.phase!=="CHECKPOINT"||this.now()<=this.checkpoint+GRACE_MS)return null;
  this.phase="HOLD_CHECKPOINT_MISSING";return {stage:"CHECKPOINT_MISSING",side:this.side};
 }
 observe(q){
  if(!this.fresh(q))return null;
  const expired=this.expireCheckpoint();if(expired)return {notice:expired};
  if(this.phase==="CHECKPOINT"){
   if(q.observedAt<this.checkpoint||q.exchangeAt<this.checkpoint)return null;
   const px=this.side==="YES"?q.yesBid:10000-q.yesAsk;
   if(px<=0||px>5000){
    this.phase="HOLD_ORIGINAL";return {notice:{stage:px<=0?"STOP_NO_EXECUTABLE_BID":"CHECKPOINT_HOLD",side:this.side,bidUnits:px}};
   }
   const limit=Math.max(1,px-100);this.phase="STOP_PENDING";
   return {kind:"STOP",side:this.side,limit,signalAt:q.observedAt,
     order:orderPayload({ticker:q.ticker,side:this.side,action:"SELL",count:format(this.qty,2),limit:format(limit,4),
       clientId:id("managed-stop",q.ticker),exchangeIndex:q.exchangeIndex})};
  }
  if(this.phase==="WAIT_FLIP"){
   const side=opposite(this.side),ask=side==="YES"?q.yesAsk:10000-q.yesBid;
   if(q.observedAt<=this.soldAt||ask!==8000)return null;
   if(this.flipCount<=0){this.phase="FLAT_BUDGET";return {notice:{stage:"REENTRY_BUDGET_UNAVAILABLE",side}};}
   this.phase="FLIP_PENDING";
   return {kind:"REENTRY",side,limit:8000,signalAt:q.observedAt,
     order:orderPayload({ticker:q.ticker,side,action:"BUY",count:format(this.flipCount*100,2),limit:"0.8000",
       clientId:id("managed-reentry",q.ticker),exchangeIndex:q.exchangeIndex})};
  }
  return null;
 }
 async submit(a){
  const expected=a.kind==="STOP"?"STOP_PENDING":"FLIP_PENDING";
  if(this.phase!==expected)throw Error("MANAGED_STAGE_MISMATCH");
  if(this.now()>=this.close||this.now()>=this.permit.expiresAt||this.now()-a.signalAt>250){
   this.phase=a.kind==="STOP"?"HOLD_STALE_STOP":"FLAT_STALE_REENTRY";
   return {stage:"STALE_BEFORE_SUBMIT",kind:a.kind,side:a.side};
  }
  try{
   const r=confirmedIOC(await this.kalshi("POST","/portfolio/events/orders",a.order),a.order),q=fixed(r.filled,2);
   if(a.kind==="STOP"){
    if(q===this.qty){
     // Use the original verified cash and conservative maximum loss, without
     // reading the balance or increasing the original 7% stake mid-market.
     const loss=Math.max(0,this.qty*(8500-a.limit)+2*feeReserve(this.qty));
     const available=Math.min(this.permit.cashCents,this.permit.exchangeCashCents)*10000-loss;
     const budget=this.permit.budgetCents*10000-Math.ceil(loss*ALLOCATION_PERCENT/1000000)*10000;
     this.flipCount=Math.max(0,Math.min(Math.floor(this.qty/100),Math.floor(Math.min(available,budget)/820000)));
     this.soldAt=this.now();this.phase="WAIT_FLIP";
    }else this.phase=q?"HOLD_PARTIAL_STOP":"HOLD_UNFILLED_STOP";
   }else this.phase=q?"HOLD_REENTRY":"FLAT_UNFILLED_REENTRY";
   return {stage:a.kind+"_RESULT",side:a.side,limitUnits:a.limit,orderId:r.orderId,requested:r.requested,filled:r.filled,phase:this.phase};
  }catch(e){this.phase="UNCERTAIN";throw e;}
 }
}
function fail(code){throw Object.assign(Error(code),{status:409});}
async function allRows(kalshi,path,key,params){
 let cursor="",out=[];
 for(let i=0;i<20;i++){
  const qs=new URLSearchParams({...params,limit:"1000"});if(cursor)qs.set("cursor",cursor);
  const page=await kalshi("GET",path+"?"+qs.toString());
  if(!Array.isArray(page?.[key])||typeof page.cursor!=="string")fail("MANAGED_HISTORY_INCOMPLETE");
  out.push(...page[key]);if(!page.cursor)return out;
  if(page.cursor===cursor)fail("MANAGED_HISTORY_INCOMPLETE");cursor=page.cursor;
 }
 fail("MANAGED_HISTORY_INCOMPLETE");
}
// Read-only recovery of all actual orders/fills. Stable stage IDs survive
// a lost stream response and prevent blind retries of uncertain orders.
async function recoverManagedCycle(kalshi,{ticker,orderId,side},now=Date.now()){
 if(!/^KXBTC15M-[A-Za-z0-9-]{1,100}$/.test(ticker||"")||!["YES","NO"].includes(side)||
    typeof orderId!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(orderId))fail("MANAGED_RECOVERY_INVALID");
 const market=(await kalshi("GET","/markets/"+encodeURIComponent(ticker)))?.market,close=Date.parse(market?.close_time);
 if(market?.ticker!==ticker||!Number.isFinite(close)||now<close||!["settled","finalized"].includes(market.status)||
    !["yes","no"].includes(market.result)||!Number.isSafeInteger(market.exchange_index)||market.exchange_index<0)fail("MANAGED_SETTLEMENT_PENDING");
 if(now-close<60000)fail("MANAGED_SETTLEMENT_HISTORY_WAIT");
 const exchangeIndex=market.exchange_index,params={ticker,exchange_index:String(exchangeIndex),subaccount:"0"};
 const [orders,rows,settlements]=await Promise.all([
  allRows(kalshi,"/portfolio/orders","orders",params),allRows(kalshi,"/portfolio/fills","fills",params),
  allRows(kalshi,"/portfolio/settlements","settlements",params)]);
 const stages=[
  {name:"ENTRY",client:id("pattern-entry",ticker),side,action:"BUY"},
  {name:"STOP",client:id("managed-stop",ticker),side,action:"SELL"},
  {name:"REENTRY",client:id("managed-reentry",ticker),side:opposite(side),action:"BUY"}];
 const ids=new Set(),fillIds=new Set(),accounted=new Set();
 for(const o of orders){
  if(o.ticker!==ticker||o.exchange_index!==exchangeIndex||(o.subaccount_number!=null&&o.subaccount_number!==0)||
     typeof o.order_id!=="string"||ids.has(o.order_id)||!["executed","canceled"].includes(o.status)||
     fixed(o.remaining_count_fp,2)!==0)fail("MANAGED_ORDER_HISTORY_MISMATCH");
  ids.add(o.order_id);
  if(!stages.some(s=>s.client===o.client_order_id)&&fixed(o.fill_count_fp,2)!==0)fail("MANAGED_EXTERNAL_ORDER");
 }
 for(const s of stages){
  const matches=orders.filter(o=>o.client_order_id===s.client);if(matches.length>1)fail("MANAGED_DUPLICATE_STAGE");
  const o=matches[0];if(!o){s.qty=0;s.cost=0;s.fee=0;continue;}
  const expected=s.action==="BUY"?(s.side==="YES"?"bid":"ask"):(s.side==="YES"?"ask":"bid");
  if(o.book_side!==expected||(s.name==="ENTRY"&&o.order_id!==orderId))fail("MANAGED_ORDER_IDENTITY_MISMATCH");
  const px=s.side==="YES"?fixed(o.yes_price_dollars,4):10000-fixed(o.yes_price_dollars,4);
  const qty=fixed(o.fill_count_fp,2),requested=fixed(o.initial_count_fp,2);
  if(qty>requested||requested>10000||px<=0||px>=10000||
     (s.name==="ENTRY"&&px>8500)||(s.name==="REENTRY"&&px>8000))fail("MANAGED_ORDER_LIMIT_MISMATCH");
  accounted.add(o.order_id);
  const own=rows.filter(r=>r.order_id===o.order_id);
  for(const r of own){
   if(fillIds.has(r.fill_id)||(r.subaccount_number!=null&&r.subaccount_number!==0))fail("MANAGED_FILL_IDENTITY_MISMATCH");
   fillIds.add(r.fill_id);
  }
  let info;
  try{info=reconcileFills(own,{ticker,side:expected,price:o.yes_price_dollars,reduce_only:s.action==="SELL",exchange_index:exchangeIndex},
    {orderId:o.order_id,filled:format(qty,2)},s.side);}
  catch(e){fail(/^FILL_[A-Z_]+$/.test(e.message)?"MANAGED_"+e.message:"MANAGED_FILL_INVALID");}
  Object.assign(s,{qty,cost:info.notionalMicros,fee:info.feeMicros,orderId:o.order_id,createdAt:Date.parse(o.created_time)});
 }
 if(rows.some(r=>!accounted.has(r.order_id)))fail("MANAGED_EXTERNAL_FILL");
 const [entry,stop,flip]=stages;
 if(!entry.qty||entry.orderId!==orderId||stop.qty>entry.qty||flip.qty>entry.qty||
    (flip.orderId&&(!stop.orderId||stop.qty!==entry.qty))||
    (stop.orderId&&(!Number.isFinite(stop.createdAt)||stop.createdAt<close-46000||stop.createdAt>=close))||
    (flip.orderId&&(!Number.isFinite(flip.createdAt)||flip.createdAt<stop.createdAt||flip.createdAt>=close)))
  fail("MANAGED_STAGE_QUANTITY_MISMATCH");
 const remaining=entry.qty-stop.qty,expectedRevenue=(market.result===side.toLowerCase()?remaining:flip.qty)*10000;
 const fee=entry.fee+stop.fee+flip.fee,actual=settlements.filter(s=>s.ticker===ticker&&s.exchange_index===exchangeIndex);
 if(actual.length!==settlements.length||actual.length>1)fail("MANAGED_SETTLEMENT_MISMATCH");
 let settledAt=Date.parse(market.settlement_ts),settlementMicros=0;
 if(actual.length===1){
  const s=actual[0];if(s.market_result!==market.result||fixed(s.revenue_dollars,6)!==expectedRevenue||
    fixed(s.fee_cost,6)>fee)fail("MANAGED_SETTLEMENT_MISMATCH");
  if(!stop.orderId&&!flip.orderId){
   const own=side.toLowerCase(),other=opposite(side).toLowerCase();
   if(fixed(s[own+"_count_fp"],2)!==entry.qty||fixed(s[other+"_count_fp"],2)!==0||
      fixed(s[own+"_total_cost_dollars"],6)!==entry.cost||fixed(s.fee_cost,6)!==fee)fail("MANAGED_SETTLEMENT_MISMATCH");
  }
  settledAt=Date.parse(s.settled_time);settlementMicros=expectedRevenue;
 }else{
  // A completely sold position may have no settlement record. Wait for
  // finalization plus a minute of history visibility; never infer a missing payout.
  if(remaining||flip.qty||now-close<60000)fail("MANAGED_SETTLEMENT_PENDING");
  if(!Number.isFinite(settledAt))settledAt=close;
 }
 if(!Number.isFinite(settledAt)||settledAt<close||settledAt>now)fail("MANAGED_SETTLEMENT_TIME_INVALID");
 return {ticker,orderId,quantity:format(entry.qty,2),notionalMicros:entry.cost+flip.cost,feeMicros:fee,
   revenueMicros:stop.cost+settlementMicros,saleMicros:stop.cost,settlementMicros,settledAt,
   exitQuantity:format(stop.qty,2),reentryQuantity:format(flip.qty,2),
   stopOrderId:stop.orderId??null,reentryOrderId:flip.orderId??null};
}
module.exports={ManagedBtcCycle,recoverManagedCycle,VERSION,id};
