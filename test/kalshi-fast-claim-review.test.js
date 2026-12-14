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
