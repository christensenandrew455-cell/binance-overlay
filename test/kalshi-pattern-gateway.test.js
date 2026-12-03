"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {matchesEvidence}=require("../lib/kalshi-pattern-schedule");
const {enter,exit,fills,bookSample}=require("../lib/kalshi-pattern-gateway");
const closeTime="2026-12-02T15:15:00Z",close=Date.parse(closeTime),entryAt=close-9*60000;
const ticker="KXBTC15M-TEST";
const prior={ticker,closeTime,exchangeIndex:2,observedAt:close-12*60000,yesBid:6900,yesAsk:7100};
const entry={ticker,closeTime,exchangeIndex:2,observedAt:entryAt,yesBid:4900,yesAsk:5100};
const funds=async()=>({equityCents:100000,cashCents:100000,exchangeCashCents:100000});
function fake(){
 const writes=[];let positions=[],fillRows=[];
 return {writes,setPositions:p=>{positions=p;},setFills:f=>{fillRows=f;},
  async kalshi(method,path,body){
   if(method==="GET"&&path.startsWith("/portfolio/positions"))return {market_positions:positions,cursor:""};
   if(method==="GET"&&path.startsWith("/portfolio/fills"))return {fills:fillRows,cursor:""};
   if(method==="POST"&&path==="/portfolio/events/orders"){
    writes.push(body);
    return {order_id:"order"+writes.length,client_order_id:body.client_order_id,fill_count:"2.00",remaining_count:"0.00"};
   }
   throw Error("unexpected path");
  }};
}
const base={marketFunds:funds,prior,entry,id:1,mirrored:false,anchorCents:100000,wagerCents:30000,now:()=>entryAt+1000};
test("signed evidence: exact time, direction, same coin, no mirrored assumption",()=>{
 assert.equal(matchesEvidence(prior,entry,1,false).side,"NO");
 assert.equal(matchesEvidence(prior,entry,1,true),null);
 assert.equal(matchesEvidence({...prior,observedAt:prior.observedAt+2001},entry,1,false),null);
 assert.equal(matchesEvidence({...prior,ticker:"KXETH15M-TEST"},entry,1,false),null);
 assert.equal(matchesEvidence({...prior,yesBid:2900,yesAsk:3100},entry,1,true).side,"YES");
 assert.deepEqual(bookSample({yes_dollars:[["0.49","5.00"]],no_dollars:[["0.49","1.00"]]}),{yesBid:4900,yesAsk:5100});
 assert.equal(bookSample({yes_dollars:[["0.55","1.00"]],no_dollars:[["0.46","1.00"]]}),null);
});
test("live gateway mock: buy NO, actual fills, reduce-only sell NO, net fees",async()=>{
 const f=fake();
 const p=await enter({...base,kalshi:f.kalshi});
 assert.equal(f.writes.length,1);
 assert.equal(f.writes[0].side,"ask");assert.equal(f.writes[0].price,"0.4900");
 assert.equal(p.receipt.filled,"2.00");
 f.setFills([{fill_id:"buy1",ticker,order_id:"order1",book_side:"ask",count_fp:"2.00",yes_price_dollars:"0.4900",fee_cost:"0.0400"}]);
 assert.deepEqual(await fills(f.kalshi,p),{quantity:"2.00",notionalMicros:1020000,feeMicros:40000});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-2.00"}]);
 const q={...entry,observedAt:entryAt+60000,yesBid:900,yesAsk:1000};
 const sale=await exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>q.observedAt+100});
 assert.equal(f.writes[1].side,"bid");assert.equal(f.writes[1].price,"0.1000");
 assert.equal(f.writes[1].reduce_only,true);
 f.setFills([{fill_id:"sell1",ticker,order_id:"order2",book_side:"bid",count_fp:"2.00",yes_price_dollars:"0.1000",fee_cost:"0.0200"}]);
 assert.deepEqual(await fills(f.kalshi,sale),{quantity:"2.00",notionalMicros:1800000,feeMicros:20000});
});
test("blocked or stale entries do not submit",async()=>{
 const f=fake();
 await assert.rejects(enter({...base,kalshi:f.kalshi,now:()=>entryAt+6001}),/PATTERN_QUOTE_STALE/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,anchorCents:200000}),/PATTERN_DRAWDOWN_LOCK/);
 f.setPositions([{ticker,exchange_index:2,position_fp:"1.00"}]);
 await assert.rejects(enter({...base,kalshi:f.kalshi}),/OPEN_POSITION_EXISTS/);
 assert.equal(f.writes.length,0);
});
test("no exit may open an opposing or oversized position",async()=>{
 const f=fake();const p=await enter({...base,kalshi:f.kalshi});
 const q={...entry,observedAt:entryAt+60000,yesBid:900,yesAsk:1000};
 f.setPositions([{ticker,exchange_index:2,position_fp:"2.00"}]);
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>q.observedAt+100}),/PATTERN_POSITION_MISMATCH/);
 f.setPositions([{ticker,exchange_index:2,position_fp:"-3.00"}]);
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>q.observedAt+100}),/PATTERN_POSITION_MISMATCH/);
 assert.equal(f.writes.length,1);
});
