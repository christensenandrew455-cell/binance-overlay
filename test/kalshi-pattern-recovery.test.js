"use strict";
const test=require("node:test"),a=require("node:assert/strict"),crypto=require("node:crypto");
const {recoverSettledEntry,fills}=require("../lib/kalshi-pattern-gateway");
const ticker="KXBNB15M-TEST",orderId="order-bnb-01",id=crypto.createHash("sha256").update("pattern-entry:"+ticker).digest("hex").slice(0,32);
const order={order_id:orderId,client_order_id:id,ticker,book_side:"ask",exchange_index:2,
 status:"executed",fill_count_fp:"10.00",remaining_count_fp:"0.00",yes_price_dollars:"0.4900"};
const row={fill_id:"fill-1",order_id:orderId,ticker,exchange_index:2,book_side:"ask",count_fp:"10.00",yes_price_dollars:"0.5000",fee_cost:"0.1750"};
const settlement={ticker,exchange_index:2,market_result:"no",yes_count_fp:"0.00",no_count_fp:"10.00",no_total_cost_dollars:"5.0000",fee_cost:"0.1750",revenue_dollars:"10.0000",settled_time:"2026-12-03T08:00:00Z"};
function fake({s=settlement,rows=[row],o=order}={}){
 return async(method,path)=>{
  a.equal(method,"GET");
  if(path.startsWith("/portfolio/orders/"))return {order:o};
  if(path.startsWith("/portfolio/fills?")){a.ok(path.includes("exchange_index=2"));return {fills:rows,cursor:""};}
  if(path.startsWith("/portfolio/settlements?"))return {settlements:[s],cursor:""};
  throw Error("unexpected route");
 };
}
test("recover settled BNB only after matching actual order, fills and settlement",async()=>{
 const r=await recoverSettledEntry(fake(),{ticker,orderId,side:"NO"});
 a.equal(r.quantity,"10.00");a.equal(r.notionalMicros,5000000);a.equal(r.feeMicros,175000);
 a.equal(r.revenueMicros,10000000);a.equal(r.revenueMicros-r.notionalMicros-r.feeMicros,4825000);
 await a.rejects(recoverSettledEntry(fake({rows:[]}),{ticker,orderId,side:"NO"}),/PATTERN_FILL_HISTORY_PENDING/);
 await a.rejects(recoverSettledEntry(fake({s:{...settlement,no_count_fp:"11.00"}}),{ticker,orderId,side:"NO"}),/RECOVERY_SETTLEMENT_MISMATCH/);
 await a.rejects(recoverSettledEntry(fake({o:{...order,client_order_id:"other"}}),{ticker,orderId,side:"NO"}),/RECOVERY_ORDER_MISMATCH/);
});
