"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {matchesEvidence}=require("../lib/kalshi-pattern-schedule");
const {enter,exit,fills,bookSample,exitBookSample}=require("../lib/kalshi-pattern-gateway");
const closeTime="2026-12-02T15:15:00Z",close=Date.parse(closeTime),entryAt=close-9*60000;
const ticker="KXBTC15M-TEST";
const prior={ticker,closeTime,exchangeIndex:2,observedAt:close-12*60000,yesBid:6900,yesAsk:7100};
const entry={ticker,closeTime,exchangeIndex:2,observedAt:entryAt,yesBid:4900,yesAsk:5100};
const funds=async()=>({equityCents:100000,cashCents:100000,exchangeCashCents:100000});
function fake(){
 const writes=[];let positions=[],fillRows=[],nextFill="2.00",book=null;
 return {writes,setBook:q=>{book=q;},setNextFill:q=>{nextFill=q;},setPositions:p=>{positions=p;},setFills:f=>{fillRows=f;},
  async kalshi(method,path,body){
   if(method==="GET"&&path.startsWith("/portfolio/positions"))return {market_positions:positions,cursor:""};
   if(method==="GET"&&path.startsWith("/portfolio/fills"))return {fills:fillRows,cursor:""};
   if(method==="GET"&&path.startsWith("/markets/orderbooks?"))return {orderbooks:book?[{ticker,orderbook_fp:book}]:[]};
   if(method==="POST"&&path==="/portfolio/events/orders"){
    writes.push(body);
    return {order_id:"order"+writes.length,client_order_id:body.client_order_id,fill_count:nextFill,remaining_count:"0.00"};
   }
   throw Error("unexpected path");
  }};
}
const base={marketFunds:funds,prior,entry,id:1,mirrored:false,anchorCents:100000,wagerCents:128,now:()=>entryAt+1000};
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
 assert.equal(f.writes[0].side,"ask");assert.equal(f.writes[0].price,"0.4600");
 assert.equal(p.limitUnits,5400);
 assert.equal(f.writes[0].count,"2.00");
 assert.equal(p.receipt.filled,"2.00");
 assert.equal(f.writes[0].time_in_force,"immediate_or_cancel");
 f.setFills([{fill_id:"buy1",ticker,order_id:"order1",book_side:"ask",count_fp:"2.00",yes_price_dollars:"0.4900",fee_cost:"0.0400"}]);
 assert.deepEqual(await fills(f.kalshi,p),{quantity:"2.00",notionalMicros:1020000,feeMicros:40000});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-2.00"}]);
 const q={...entry,observedAt:entryAt+60000,yesBid:900,yesAsk:1000};
 const sale=await exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>q.observedAt+100});
 assert.equal(f.writes[1].side,"bid");assert.equal(f.writes[1].price,"0.1300");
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

test("exit-only bid does not require an opposite book",()=>{
 assert.deepEqual(exitBookSample({yes_dollars:[["0.52","19.89"]]},"YES"),{yesBid:5200,yesAsk:10000});
 assert.deepEqual(exitBookSample({no_dollars:[["0.52","19.89"]]},"NO"),{yesBid:0,yesAsk:4800});
 assert.equal(exitBookSample({yes_dollars:[["0.52","19.89"]]},"NO"),null);
 assert.equal(bookSample({no_dollars:[["0.52","19.89"]]}),null);
});
test("partial IOC exit retries only the actual remaining held quantity with a fresh bid",async()=>{
 const f=fake();f.setNextFill("109.00");
 const p=await enter({...base,wagerCents:6976,kalshi:f.kalshi});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-109.00"}]);
 f.setNextFill("19.89");
 const q={...entry,...exitBookSample({no_dollars:[["0.52","19.89"]]},"NO"),observedAt:entryAt+60000};
 const first=await exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>q.observedAt+100});
 assert.equal(first.receipt.filled,"19.89");
 assert.equal(f.writes[1].count,"109.00");
 f.setPositions([{ticker,exchange_index:2,position_fp:"-89.11"}]);
 f.setNextFill("89.11");
 const fresh={...q,...exitBookSample({no_dollars:[["0.51","89.11"]]},"NO"),observedAt:q.observedAt+3000};
 const second=await exit({kalshi:f.kalshi,position:p,quote:fresh,attempt:2,now:()=>fresh.observedAt+100});
 assert.equal(second.receipt.filled,"89.11");
 assert.equal(f.writes[2].count,"89.11");
 assert.equal(f.writes[1].price,"0.5100");
 assert.equal(f.writes[2].price,"0.5200");
 assert.equal(f.writes[2].reduce_only,true);
 assert.notEqual(f.writes[1].client_order_id,f.writes[2].client_order_id);
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:{...fresh,yesAsk:10000},attempt:3,now:()=>fresh.observedAt+100}),/PATTERN_EXIT_NO_BID/);
 assert.equal(f.writes.length,3);
});

test("IOC requests full budget and accepts 40 of 60 contracts, then exits actual held quantity",async()=>{
 const f=fake();f.setNextFill("40.00");
 const p=await enter({...base,wagerCents:3840,kalshi:f.kalshi});
 assert.equal(p.receipt.requested,"60.00");assert.equal(p.receipt.filled,"40.00");
 assert.equal(f.writes.length,1);assert.equal(f.writes[0].count,"60.00");
 assert.equal(f.writes[0].time_in_force,"immediate_or_cancel");
 assert.equal(f.writes[0].price,"0.4600");
 f.setFills([{fill_id:"entry40",ticker,order_id:"order1",book_side:"ask",count_fp:"40.00",yes_price_dollars:"0.4900",fee_cost:"0.70"}]);
 assert.deepEqual(await fills(f.kalshi,p),{quantity:"40.00",notionalMicros:20400000,feeMicros:700000});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-40.00"}]);f.setNextFill("10.00");
 const q={...entry,observedAt:entryAt+60000,yesBid:900,yesAsk:1000};
 const first=await exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>q.observedAt+100});
 assert.equal(f.writes[1].count,"40.00");assert.equal(first.receipt.filled,"10.00");
 assert.equal(f.writes[1].reduce_only,true);
 f.setPositions([{ticker,exchange_index:2,position_fp:"-30.00"}]);f.setNextFill("30.00");
 const fresh={...q,observedAt:q.observedAt+3000};
 const second=await exit({kalshi:f.kalshi,position:p,quote:fresh,attempt:2,now:()=>fresh.observedAt+100});
 assert.equal(f.writes[2].count,"30.00");assert.equal(second.receipt.filled,"30.00");
 assert.equal(f.writes[2].reduce_only,true);
});
test("IOC with no executable liquidity returns a confirmed zero fill",async()=>{
 const f=fake();f.setNextFill("0.00");
 const p=await enter({...base,wagerCents:3840,kalshi:f.kalshi});
 assert.equal(p.receipt.requested,"60.00");assert.equal(p.receipt.filled,"0.00");
 assert.equal(f.writes.length,1);
});

test("fresh actual balances authorize a funded purchase without a cached preparation proof",async()=>{
 const f=fake();f.setNextFill("62.00");
 const marketFunds=async()=>({equityCents:13240,cashCents:13240,exchangeCashCents:3972});
 const p=await enter({...base,anchorCents:16484,wagerCents:4945,requireFunded:true,marketFunds,kalshi:f.kalshi});
 assert.equal(p.budgetCents,3972);assert.equal(p.cashCents,13240);
 assert.equal(p.receipt.requested,"62.00");assert.equal(f.writes.length,1);
});
test("fresh destination shortfall still prevents the order write",async()=>{
 const f=fake();
 const marketFunds=async()=>({equityCents:13240,cashCents:13240,exchangeCashCents:3971});
 await assert.rejects(enter({...base,anchorCents:16484,wagerCents:4945,requireFunded:true,marketFunds,kalshi:f.kalshi}),/PATTERN_FUNDING_REQUIRED/);
 assert.equal(f.writes.length,0);
});

test("fresh risk validation rejects a real cash shortfall even when the destination is funded",async()=>{
 const f=fake();
 const marketFunds=async()=>({equityCents:13241,cashCents:4000,exchangeCashCents:3972});
 await assert.rejects(enter({...base,anchorCents:16484,wagerCents:4945,requireFunded:true,marketFunds,kalshi:f.kalshi}),/PATTERN_BUDGET_UNAVAILABLE/);
 assert.equal(f.writes.length,0);
});
test("fresh risk validation rejects current drawdown even with an old valid phone policy",async()=>{
 const f=fake();
 const marketFunds=async()=>({equityCents:8200,cashCents:8200,exchangeCashCents:4000});
 await assert.rejects(enter({...base,anchorCents:16484,wagerCents:4945,requireFunded:true,marketFunds,kalshi:f.kalshi}),/PATTERN_DRAWDOWN_LOCK/);
 assert.equal(f.writes.length,0);
});

test("live entry quotes preserve one real ask and reject unavailable or invalid books",()=>{
 const {liveBookSample}=require("../lib/kalshi-pattern-gateway");
 assert.deepEqual(liveBookSample({yes_dollars:[["0.90","1.00"]],no_dollars:[]}),{quote:{yesBid:9000,yesAsk:10000}});
 assert.deepEqual(liveBookSample({yes_dollars:[],no_dollars:[["0.80","2.00"]]}),{quote:{yesBid:0,yesAsk:2000}});
 assert.deepEqual(liveBookSample({yes_dollars:[],no_dollars:[]}),{reason:"NO_EXECUTABLE_ASK"});
 assert.deepEqual(liveBookSample({yes_dollars:[["0.90","0.00"]]}),{reason:"NO_EXECUTABLE_ASK"});
 assert.deepEqual(liveBookSample({yes_dollars:[["0.60","1.00"]],no_dollars:[["0.40","1.00"]]}),{reason:"CROSSED_BOOK"});
 assert.deepEqual(liveBookSample({yes_dollars:[["oops","1.00"]]}),{reason:"INVALID_BOOK_SCHEMA"});
 assert.equal(bookSample({yes_dollars:[["0.90","1.00"]]}),null);
});

test("24c total budget submits both 20c entry sides with at most 22c limit",async()=>{
 const {RULE_ID}=require("../lib/kalshi-60-live");
 for(const mirrored of [false,true]){
  const f=fake();f.setNextFill("1.00");
  f.setBook(mirrored?{yes_dollars:[["0.80","1.00"]]}:{no_dollars:[["0.80","1.00"]]});
  const p={...prior,observedAt:close-100000,yesBid:mirrored?9000:0,yesAsk:mirrored?10000:1000};
  const e={...entry,observedAt:close-50000,yesBid:mirrored?8000:0,yesAsk:mirrored?10000:2000};
  const args={...base,id:RULE_ID,prior:p,entry:e,mirrored,wagerCents:24,requireFunded:true,now:()=>e.observedAt+100,kalshi:f.kalshi};
  const result=await enter(args);
  assert.equal(result.budgetCents,24);assert.equal(result.limitUnits,2200);
  assert.equal(f.writes[0].price,mirrored?"0.7800":"0.2200");
  assert.equal(f.writes[0].count,"1.00");
  const g=fake();
  await assert.rejects(enter({...args,wagerCents:21,kalshi:g.kalshi}),/PATTERN_BUDGET_UNAVAILABLE/);
  assert.equal(g.writes.length,0);
 }
});

test("fresh pre-submit book rejects the two recorded collapsed 21c signals",async()=>{
 const {RULE_ID}=require("../lib/kalshi-60-live");
 for(const [ask,expected] of [["0.0840","PATTERN_ENTRY_MOMENTUM_LOST"],["0.0450","PATTERN_ENTRY_MOMENTUM_LOST"],["0.2300","PATTERN_ENTRY_PRICE_MOVED"]]){
  for(const mirrored of [false,true]){
   const f=fake();f.setNextFill("1.00");
   const bid=(1-Number(ask)).toFixed(4);
   f.setBook(mirrored?{yes_dollars:[[bid,"1.00"]]}:{no_dollars:[[bid,"1.00"]]});
   const p={...prior,observedAt:close-100000,yesBid:mirrored?9000:0,yesAsk:mirrored?10000:1000};
   const e={...entry,observedAt:close-50000,yesBid:mirrored?7900:0,yesAsk:mirrored?10000:2100};
   await assert.rejects(enter({...base,id:RULE_ID,prior:p,entry:e,mirrored,wagerCents:24,now:()=>e.observedAt+100,kalshi:f.kalshi}),new RegExp(expected));
   assert.equal(f.writes.length,0);
  }
 }
});
test("market close during position lookup cannot send an exit",async()=>{
 const f=fake();const p=await enter({...base,kalshi:f.kalshi});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-2.00"}]);
 const q={...entry,observedAt:close-100,yesBid:900,yesAsk:1000};
 let n=0;
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>++n<3?close-50:close+1}),/PATTERN_MARKET_CLOSED/);
 assert.equal(f.writes.length,1);
});

test("adaptive IOC uses 2c cushion and sizes at the worst price plus fees",async()=>{
 const {RULE_ID}=require("../lib/kalshi-adaptive-btc");
 const e={...entry,observedAt:close-120000,yesBid:6900,yesAsk:7100};
 const p={...prior,observedAt:e.observedAt-180000,yesBid:8100,yesAsk:8300};
 const f=fake();f.setNextFill("2.00");
 f.setBook({yes_dollars:[["0.67","200.00"]],no_dollars:[["0.31","200.00"]]});
 const args={...base,id:RULE_ID,prior:p,entry:e,mirrored:true,wagerCents:2400,
   anchorCents:8000,marketFunds:async()=>({equityCents:8000,cashCents:8000,exchangeCashCents:8000}),requireFunded:true,
   now:()=>e.observedAt+2200};
 const r=await enter({...args,kalshi:f.kalshi});
 assert.equal(r.limitUnits,3300);
 assert.equal(r.receipt.requested,"68.00");
 assert.equal(f.writes[0].price,"0.6700");
 assert.equal(f.writes[0].time_in_force,"immediate_or_cancel");
 const g=fake();g.setBook({yes_dollars:[["0.66","200.00"]],no_dollars:[["0.31","200.00"]]});
 await assert.rejects(enter({...args,kalshi:g.kalshi}),/PATTERN_ENTRY_PRICE_MOVED/);
 assert.equal(g.writes.length,0);
});

test("adaptive retries a confirmed empty IOC once with a new id, unchanged price cap and fresh risk",async()=>{
 const {RULE_ID}=require("../lib/kalshi-adaptive-btc");
 const e={...entry,observedAt:close-120000,yesBid:6900,yesAsk:7100};
 const p={...prior,observedAt:e.observedAt-180000,yesBid:8100,yesAsk:8300};
 const f=fake();f.setNextFill("0.00");
 f.setBook({yes_dollars:[["0.69","200.00"]],no_dollars:[["0.30","200.00"]]});
 const transport=async(method,path,body)=>{
   const r=await f.kalshi(method,path,body);
   if(method==="POST"&&f.writes.length===1)f.setNextFill("2.00");
   return r;
 };
 const args={...base,id:RULE_ID,prior:p,entry:e,mirrored:true,wagerCents:50,
  anchorCents:500,marketFunds:async()=>({equityCents:500,cashCents:500,exchangeCashCents:500}),
  requireFunded:true,now:()=>e.observedAt+1000};
 // $0.50 affords one contract at the 33c upper bound plus fees.
 const g=fake();g.setNextFill("0.00");
 g.setBook({yes_dollars:[["0.69","200.00"]],no_dollars:[["0.30","200.00"]]});
 const r=await enter({...args,kalshi:g.kalshi});
 assert.equal(r.receipt.filled,"0.00");
 assert.equal(r.timing.attempts,2);
 assert.equal(g.writes.length,2);
 assert.notEqual(g.writes[0].client_order_id,g.writes[1].client_order_id);
 assert.equal(g.writes[0].price,g.writes[1].price);
 assert.equal(g.writes[0].count,"1.00");
 const h=fake();h.setNextFill("0.00");h.setBook({yes_dollars:[["0.69","200.00"]],no_dollars:[["0.30","200.00"]]});
 const got=await enter({...args,wagerCents:100,kalshi:transport});
 assert.equal(got.receipt.filled,"2.00");
 assert.equal(got.timing.attempts,2);
 const unknown=fake();unknown.setNextFill("0.00");
 unknown.setBook({yes_dollars:[["0.69","200.00"]],no_dollars:[["0.30","200.00"]]});
 await assert.rejects(enter({...args,kalshi:async(m,p,b)=>{
   if(m==="POST"&&unknown.writes.length===1)throw Error("network write uncertain");
   return unknown.kalshi(m,p,b);
 }}),/network write uncertain/);
 assert.equal(unknown.writes.length,1);
});
