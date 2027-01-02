"use strict";
const test=require("node:test"),assert=require("node:assert/strict"),crypto=require("node:crypto");
const {reviewFastClaim}=require("../lib/kalshi-fast-claim-review");
const ticker="KXBTC15M-TEST",close=1000000,now=close+120000;
const id=crypto.createHash("sha256").update("pattern-entry:"+ticker).digest("hex").slice(0,32);
function fake(orders=[],cursor="",positions=[]){return async(method,path)=>{
 assert.equal(method,"GET");
 if(path.startsWith("/markets/"))return {market:{ticker,close_time:new Date(close).toISOString(),status:"finalized",exchange_index:0}};
 if(path.startsWith("/portfolio/orders?"))return {orders,cursor};
 if(path.startsWith("/portfolio/positions?"))return {market_positions:positions,cursor:""};
 throw Error("unexpected "+path);
};}
test("review no order or confirmed zero fill after close only",async()=>{
 assert.deepEqual(await reviewFastClaim(fake(),ticker,now),{ticker,state:"NO_FILL"});
 await assert.rejects(reviewFastClaim(fake(),ticker,close+59999),/WAIT_FOR_SETTLEMENT/);
 assert.equal((await reviewFastClaim(fake([{ticker,client_order_id:id,status:"canceled",remaining_count_fp:"0.00",fill_count_fp:"0.00"}]),ticker,now)).state,"NO_FILL");
});
test("positive fills or incomplete history never clear the lock",async()=>{
 const o={ticker,client_order_id:id,status:"executed",remaining_count_fp:"0.00",fill_count_fp:"1.00",order_id:"order-123",book_side:"bid"};
 assert.equal((await reviewFastClaim(fake([o]),ticker,now)).state,"ORDER_EXISTS");
 await assert.rejects(reviewFastClaim(fake([],"next"),ticker,now),/HISTORY_INCOMPLETE/);
 await assert.rejects(reviewFastClaim(fake([],"",[{position_fp:"1.00"}]),ticker,now),/OPEN_POSITION/);
});
const dzId=cycle=>crypto.createHash("sha256").update(`deadzone-entry:${ticker}:${cycle}`).digest("hex").slice(0,32);
const dzOrder=(cycle,fill,side="ask")=>({ticker,client_order_id:dzId(cycle),status:"executed",
 remaining_count_fp:"0.00",fill_count_fp:fill,order_id:"dz-order-"+cycle,book_side:side});
test("filled dead-zone buy lost before receipt is ORDER_EXISTS, never NO_FILL",async()=>{
 // ask = NO side. A rule-95 claim routes here; searching only
 // pattern-entry:<ticker> used to declare this NO_FILL.
 assert.deepEqual(await reviewFastClaim(fake([dzOrder(1,"2.00")]),ticker,now),
  {ticker,state:"ORDER_EXISTS",orderId:"dz-order-1",side:"NO"});
 assert.deepEqual(await reviewFastClaim(fake([dzOrder(3,"1.00","bid")]),ticker,now),
  {ticker,state:"ORDER_EXISTS",orderId:"dz-order-3",side:"YES"});
});
test("dead-zone zero fills clear, earliest filled cycle is attached",async()=>{
 assert.equal((await reviewFastClaim(fake([dzOrder(1,"0.00"),dzOrder(2,"0.00")]),ticker,now)).state,"NO_FILL");
 // Later cycles filled too: attach the earliest filled cycle as the
 // recovery anchor (recovery aggregates all cycles by client id).
 const r=await reviewFastClaim(fake([dzOrder(2,"1.00"),dzOrder(1,"0.00"),dzOrder(5,"1.00")]),ticker,now);
 assert.equal(r.state,"ORDER_EXISTS");assert.equal(r.orderId,"dz-order-2");assert.equal(r.side,"NO");
});
test("dead-zone review rejects unresolved, duplicate, and mixed-side orders",async()=>{
 await assert.rejects(reviewFastClaim(fake([{...dzOrder(1,"1.00"),status:"resting"}]),ticker,now),/ORDER_UNRESOLVED/);
 await assert.rejects(reviewFastClaim(fake([dzOrder(1,"1.00"),dzOrder(1,"1.00")]),ticker,now),/HISTORY_INCOMPLETE/);
 await assert.rejects(reviewFastClaim(fake([dzOrder(1,"1.00","bid"),dzOrder(2,"1.00","ask")]),ticker,now),/HISTORY_MISMATCH/);
 // Unrelated orders on the ticker do not block a clean NO_FILL.
 const other={ticker,client_order_id:"f".repeat(32),status:"executed",remaining_count_fp:"0.00",fill_count_fp:"1.00",order_id:"other-123",book_side:"bid"};
 assert.equal((await reviewFastClaim(fake([other]),ticker,now)).state,"NO_FILL");
});
const {adoptLivePosition}=require("../lib/kalshi-fast-claim-review");
function fakeLive(orders,positions){
 return async(method,path)=>{
  assert.equal(method,"GET");
  if(path.startsWith("/markets/"))return {market:{ticker,close_time:new Date(close).toISOString(),status:"active",exchange_index:0}};
  if(path.startsWith("/portfolio/orders?"))return {orders,cursor:""};
  if(path.startsWith("/portfolio/positions?"))return {market_positions:positions,cursor:""};
  throw Error("unexpected "+path);
 };
}
test("adopt live lost-receipt position rebuilds signed receipt record",async()=>{
 const o={...dzOrder(1,"5.00","ask"),yes_price_dollars:"0.5800"};
 const r=await adoptLivePosition(fakeLive([o],[{ticker,position_fp:"-5.00",exchange_index:0}]),ticker,close-120000);
 assert.equal(r.side,"NO");assert.equal(r.cycle,1);assert.equal(r.quantity,"5.00");
 assert.equal(r.record.receipt.orderId,"dz-order-1");
 assert.equal(r.record.order.reduce_only,false);
 assert.equal(r.record.rule.side,"NO");
});
test("adopt refuses qty mismatch or extra positions",async()=>{
 const o={...dzOrder(1,"5.00","ask"),yes_price_dollars:"0.5800"};
 await assert.rejects(adoptLivePosition(fakeLive([o],[{ticker,position_fp:"-2.00",exchange_index:0}]),ticker,close-120000),/ADOPT_POSITION_MISMATCH/);
 await assert.rejects(adoptLivePosition(fakeLive([o],[{ticker,position_fp:"-5.00",exchange_index:0},{ticker:"KXBTC15M-OTHER",position_fp:"1.00",exchange_index:0}]),ticker,close-120000),/ADOPT_NO_POSITION/);
});

test("restart review: live market with no order yet resumes same market",async()=>{
 const live=(orders=[],positions=[])=>async(method,path)=>{
  assert.equal(method,"GET");
  if(path.startsWith("/markets/"))return {market:{ticker,close_time:new Date(close).toISOString(),status:"active",exchange_index:0}};
  if(path.startsWith("/portfolio/orders?"))return {orders,cursor:""};
  if(path.startsWith("/portfolio/positions?"))return {market_positions:positions,cursor:""};
  throw Error("unexpected "+path);
 };
 const mid=close-300000; // STOP -> START mid-market
 assert.deepEqual(await reviewFastClaim(live(),ticker,mid),{ticker,state:"NO_ORDER_YET"});
 // A definite zero-fill order does not block the restart.
 assert.equal((await reviewFastClaim(live([dzOrder(1,"0.00")]),ticker,mid)).state,"NO_ORDER_YET");
 // Filled and still holding: adopt, never duplicate.
 assert.deepEqual(await reviewFastClaim(live([dzOrder(1,"5.00","ask")],[{ticker,position_fp:"-5.00"}]),ticker,mid),
  {ticker,state:"POSITION_OPEN",orderId:"dz-order-1",side:"NO"});
 // Filled and sold (flat): already traded, never re-buy this market.
 assert.deepEqual(await reviewFastClaim(live([dzOrder(1,"5.00","bid")]),ticker,mid),
  {ticker,state:"ALREADY_TRADED",orderId:"dz-order-1",side:"YES"});
 // Resting/unknown order and other-market positions still block.
 await assert.rejects(reviewFastClaim(live([{...dzOrder(1,"1.00"),status:"resting",remaining_count_fp:"1.00"}]),ticker,mid),/ORDER_UNRESOLVED/);
 await assert.rejects(reviewFastClaim(live([],[{ticker:"KXBTC15M-OTHER",position_fp:"1.00"}]),ticker,mid),/OPEN_POSITION/);
 // Position with no bot order: never trade over it.
 await assert.rejects(reviewFastClaim(live([],[{ticker,position_fp:"1.00"}]),ticker,mid),/OPEN_POSITION/);
});
