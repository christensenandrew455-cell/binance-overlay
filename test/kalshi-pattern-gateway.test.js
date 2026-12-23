"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {matchesEvidence}=require("../lib/kalshi-pattern-schedule");
const {enter,exit,fills,bookSample,exitBookSample}=require("../lib/kalshi-pattern-gateway");
const {RULE_ID}=require("../lib/kalshi-deadzone");
const closeTime="2026-12-02T20:15:00Z",close=Date.parse(closeTime),entryAt=close-360000; // sec540, blue line 3975
const ticker="KXBTC15M-TEST";
// Slow-bulk NO side: hit20, slow cross40 (dt30 6s, 9.5min left), then
// cross up blue line 3975 at sec540. NO ask = 10000 - yesBid.
const hitPrior={ticker,closeTime,exchangeIndex:2,observedAt:close-12*60000,yesBid:7000,yesAsk:7200};
const hit={ticker,closeTime,exchangeIndex:2,observedAt:close-11*60000,yesBid:8100,yesAsk:8300};
const prior={ticker,closeTime,exchangeIndex:2,observedAt:entryAt-30000,yesBid:6200,yesAsk:6400};
const entry={ticker,closeTime,exchangeIndex:2,observedAt:entryAt,yesBid:5900,yesAsk:6100};
// Fresh book at entry: NO ask 4100, inside [mark, mark+200].
const entryBook={yes_dollars:[["0.59","200.00"]],no_dollars:[["0.40","200.00"]]};
// Exit quote at the 35c lower line (NO bid 3500).
const exitQuote={...entry,observedAt:entryAt+60000,yesBid:6300,yesAsk:6500};
const funds=async()=>({equityCents:100000,cashCents:100000,exchangeCashCents:100000});
function fake(){
 const writes=[];let positions=[],fillRows=[],nextFill="2.00",book=entryBook;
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
const base={marketFunds:funds,hitPrior,hit,prior,entry,id:RULE_ID,mirrored:true,markUnits:3975,cycle:1,percent:2,anchorCents:100000,wagerCents:100,now:()=>entryAt+1000,cross40AtMs:close-570000,lastLe30AtMs:close-576000};
test("signed evidence: exact time, direction, same coin, no mirrored assumption",()=>{
 const p={ticker,closeTime,exchangeIndex:2,observedAt:close-12*60000,yesBid:6900,yesAsk:7100};
 const e={ticker,closeTime,exchangeIndex:2,observedAt:close-9*60000,yesBid:4900,yesAsk:5100};
 assert.equal(matchesEvidence(p,e,1,false).side,"NO");
 assert.equal(matchesEvidence(p,e,1,true),null);
 assert.equal(matchesEvidence({...p,observedAt:p.observedAt+2001},e,1,false),null);
 assert.equal(matchesEvidence({...p,ticker:"KXETH15M-TEST"},e,1,false),null);
 assert.equal(matchesEvidence({...p,yesBid:2900,yesAsk:3100},e,1,true).side,"YES");
 assert.deepEqual(bookSample({yes_dollars:[["0.49","5.00"]],no_dollars:[["0.49","1.00"]]}),{yesBid:4900,yesAsk:5100});
 assert.equal(bookSample({yes_dollars:[["0.55","1.00"]],no_dollars:[["0.46","1.00"]]}),null);
});
test("live gateway mock: buy NO at blue line, actual fills, reduce-only sell NO at lower line, net fees",async()=>{
 const f=fake();
 const p=await enter({...base,kalshi:f.kalshi});
 assert.equal(f.writes.length,1);
 assert.equal(f.writes[0].side,"ask");assert.equal(f.writes[0].price,"0.0100"); // NO no-limit 9900
 assert.equal(p.limitUnits,9900);
 assert.equal(f.writes[0].count,"2.00");
 assert.equal(p.receipt.filled,"2.00");
 assert.equal(f.writes[0].time_in_force,"immediate_or_cancel");
 f.setFills([{fill_id:"buy1",ticker,order_id:"order1",book_side:"ask",count_fp:"2.00",yes_price_dollars:"0.5900",fee_cost:"0.0400"}]);
 assert.deepEqual(await fills(f.kalshi,p),{quantity:"2.00",notionalMicros:820000,feeMicros:40000});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-2.00"}]);
 const sale=await exit({kalshi:f.kalshi,position:p,quote:exitQuote,attempt:1,now:()=>exitQuote.observedAt+100});
 assert.equal(f.writes[1].side,"bid");assert.equal(f.writes[1].price,"0.6800"); // NO sell limit 3200 (bid-3c floor)
 assert.equal(f.writes[1].reduce_only,true);
 f.setFills([{fill_id:"sell1",ticker,order_id:"order2",book_side:"bid",count_fp:"2.00",yes_price_dollars:"0.6500",fee_cost:"0.0200"}]);
 assert.deepEqual(await fills(f.kalshi,sale),{quantity:"2.00",notionalMicros:700000,feeMicros:20000});
});
test("blocked or stale entries do not submit",async()=>{
 const f=fake();
 await assert.rejects(enter({...base,kalshi:f.kalshi,now:()=>entryAt+6001}),/PATTERN_QUOTE_STALE/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,anchorCents:200000}),/PATTERN_DRAWDOWN_LOCK/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,id:91}),/PATTERN_NOT_MATCHED/); // old strategy rejected
 f.setPositions([{ticker,exchange_index:2,position_fp:"1.00"}]);
 await assert.rejects(enter({...base,kalshi:f.kalshi}),/OPEN_POSITION_EXISTS/);
 assert.equal(f.writes.length,0);
});
test("no exit may open an opposing or oversized position; trail sell above 40c allowed",async()=>{
 const f=fake();const p=await enter({...base,kalshi:f.kalshi});
 f.setPositions([{ticker,exchange_index:2,position_fp:"2.00"}]);
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:exitQuote,attempt:1,now:()=>exitQuote.observedAt+100}),/PATTERN_POSITION_MISMATCH/);
 f.setPositions([{ticker,exchange_index:2,position_fp:"-3.00"}]);
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:exitQuote,attempt:1,now:()=>exitQuote.observedAt+100}),/PATTERN_POSITION_MISMATCH/);
 f.setPositions([{ticker,exchange_index:2,position_fp:"-2.00"}]);
 const above={...exitQuote,yesBid:5300,yesAsk:5500}; // NO bid 4500: reverse trail sell above 40
 const sale=await exit({kalshi:f.kalshi,position:p,quote:above,attempt:1,now:()=>above.observedAt+100});
 assert.equal(sale.receipt.filled,"2.00");assert.equal(f.writes.length,2);
});

test("exit-only bid does not require an opposite book",()=>{
 assert.deepEqual(exitBookSample({yes_dollars:[["0.52","19.89"]]},"YES"),{yesBid:5200,yesAsk:10000});
 assert.deepEqual(exitBookSample({no_dollars:[["0.52","19.89"]]},"NO"),{yesBid:0,yesAsk:4800});
 assert.equal(exitBookSample({yes_dollars:[["0.52","19.89"]]},"NO"),null);
 assert.equal(bookSample({no_dollars:[["0.52","19.89"]]}),null);
});
test("partial IOC exit retries only the actual remaining held quantity with a fresh bid",async()=>{
 const f=fake();f.setNextFill("160.00");
 const p=await enter({...base,wagerCents:8000,percent:10,kalshi:f.kalshi});
 assert.equal(p.receipt.requested,"160.00"); // MAX_CONTRACTS cap
 f.setPositions([{ticker,exchange_index:2,position_fp:"-160.00"}]);
 f.setNextFill("19.89");
 const q={...entry,...exitBookSample({no_dollars:[["0.35","19.89"]]},"NO"),observedAt:entryAt+60000};
 const first=await exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>q.observedAt+100});
 assert.equal(first.receipt.filled,"19.89");
 assert.equal(f.writes[1].count,"160.00");
 f.setPositions([{ticker,exchange_index:2,position_fp:"-140.11"}]);
 f.setNextFill("140.11");
 const fresh={...q,...exitBookSample({no_dollars:[["0.34","80.11"]]},"NO"),observedAt:q.observedAt+3000};
 const second=await exit({kalshi:f.kalshi,position:p,quote:fresh,attempt:2,now:()=>fresh.observedAt+100});
 assert.equal(second.receipt.filled,"140.11");
 assert.equal(f.writes[2].count,"140.11");
 assert.equal(f.writes[1].price,"0.6800");
 assert.equal(f.writes[2].price,"0.6900");
 assert.equal(f.writes[2].reduce_only,true);
 assert.notEqual(f.writes[1].client_order_id,f.writes[2].client_order_id);
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:{...fresh,yesAsk:10000},attempt:3,now:()=>fresh.observedAt+100}),/PATTERN_EXIT_NO_BID/);
 assert.equal(f.writes.length,3);
});

test("IOC requests full budget and accepts 40 of 60 contracts, then exits actual held quantity",async()=>{
 const f=fake();f.setNextFill("40.00");
 const p=await enter({...base,wagerCents:2520,percent:10,kalshi:f.kalshi});
 assert.equal(p.receipt.requested,"60.00");assert.equal(p.receipt.filled,"40.00");
 assert.equal(f.writes.length,1);assert.equal(f.writes[0].count,"60.00");
 assert.equal(f.writes[0].time_in_force,"immediate_or_cancel");
 assert.equal(f.writes[0].price,"0.0100");
 f.setFills([{fill_id:"entry40",ticker,order_id:"order1",book_side:"ask",count_fp:"40.00",yes_price_dollars:"0.5900",fee_cost:"0.70"}]);
 assert.deepEqual(await fills(f.kalshi,p),{quantity:"40.00",notionalMicros:16400000,feeMicros:700000});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-40.00"}]);f.setNextFill("10.00");
 const first=await exit({kalshi:f.kalshi,position:p,quote:exitQuote,attempt:1,now:()=>exitQuote.observedAt+100});
 assert.equal(f.writes[1].count,"40.00");assert.equal(first.receipt.filled,"10.00");
 assert.equal(f.writes[1].reduce_only,true);
 f.setPositions([{ticker,exchange_index:2,position_fp:"-30.00"}]);f.setNextFill("30.00");
 const fresh={...exitQuote,observedAt:exitQuote.observedAt+3000};
 const second=await exit({kalshi:f.kalshi,position:p,quote:fresh,attempt:2,now:()=>fresh.observedAt+100});
 assert.equal(f.writes[2].count,"30.00");assert.equal(second.receipt.filled,"30.00");
 assert.equal(f.writes[2].reduce_only,true);
});
test("IOC with no executable liquidity returns a confirmed zero fill",async()=>{
 const f=fake();f.setNextFill("0.00");
 const p=await enter({...base,wagerCents:2520,percent:10,kalshi:f.kalshi});
 assert.equal(p.receipt.requested,"60.00");assert.equal(p.receipt.filled,"0.00");
 assert.equal(f.writes.length,1);
});

test("fresh actual balances authorize a funded purchase without a cached preparation proof",async()=>{
 const f=fake();f.setNextFill("30.00");
 // 10% of $132.40 equity = 1324c stake, exactly funded at the destination.
 const marketFunds=async()=>({equityCents:13240,cashCents:13240,exchangeCashCents:1324});
 const p=await enter({...base,anchorCents:16484,wagerCents:4945,percent:10,requireFunded:true,marketFunds,kalshi:f.kalshi});
 assert.equal(p.budgetCents,1324);assert.equal(p.cashCents,13240);
 assert.equal(p.receipt.requested,"31.00");assert.equal(f.writes.length,1);
});
test("fresh destination shortfall still prevents the order write",async()=>{
 const f=fake();
 const marketFunds=async()=>({equityCents:13240,cashCents:13240,exchangeCashCents:1323});
 await assert.rejects(enter({...base,anchorCents:16484,wagerCents:4945,percent:10,requireFunded:true,marketFunds,kalshi:f.kalshi}),/PATTERN_FUNDING_REQUIRED/);
 assert.equal(f.writes.length,0);
});

test("fresh risk validation rejects a real cash shortfall even when the destination is funded",async()=>{
 const f=fake();
 // Cash below one contract all-in (44c) cannot authorize an order.
 const marketFunds=async()=>({equityCents:13241,cashCents:40,exchangeCashCents:40});
 await assert.rejects(enter({...base,anchorCents:16484,wagerCents:4945,percent:10,requireFunded:true,marketFunds,kalshi:f.kalshi}),/PATTERN_BUDGET_UNAVAILABLE/);
 assert.equal(f.writes.length,0);
});
test("fresh risk validation rejects current drawdown even with an old valid phone policy",async()=>{
 const f=fake();
 const marketFunds=async()=>({equityCents:8200,cashCents:8200,exchangeCashCents:4000});
 await assert.rejects(enter({...base,anchorCents:16484,wagerCents:4945,percent:10,requireFunded:true,marketFunds,kalshi:f.kalshi}),/PATTERN_DRAWDOWN_LOCK/);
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

test("minimum budget submits both slow-bulk entry sides no-limit, count from trigger",async()=>{
 for(const mirrored of [false,true]){
  const f=fake();f.setNextFill("1.00");
  // YES side mirrors the NO fixtures around 50c.
  const flip=q=>mirrored?q:{...q,yesBid:10000-q.yesAsk,yesAsk:10000-q.yesBid};
  f.setBook(mirrored?entryBook:{yes_dollars:[["0.39","200.00"]],no_dollars:[["0.59","200.00"]]});
  const args={...base,hitPrior:flip(hitPrior),hit:flip(hit),prior:flip(prior),entry:flip(entry),
   mirrored,wagerCents:47,requireFunded:true,kalshi:f.kalshi};
  const result=await enter(args);
  assert.equal(result.budgetCents,47);assert.equal(result.limitUnits,9900);
  assert.equal(result.rule.side,mirrored?"NO":"YES");
  assert.equal(f.writes[0].price,mirrored?"0.0100":"0.9900");
  assert.equal(f.writes[0].count,"1.00");
  const g=fake();g.setBook(mirrored?entryBook:{yes_dollars:[["0.39","200.00"]],no_dollars:[["0.59","200.00"]]});
  await assert.rejects(enter({...args,wagerCents:41,kalshi:g.kalshi}),/PATTERN_BUDGET_UNAVAILABLE/);
  assert.equal(g.writes.length,0);
 }
});

test("fresh pre-submit book rejects collapsed entry asks; runaway ask buys (no limit)",async()=>{
 for(const [ask,expected] of [["0.0840","PATTERN_ENTRY_MOMENTUM_LOST"],["0.3900","PATTERN_ENTRY_MOMENTUM_LOST"]]){
  for(const mirrored of [false,true]){
   const f=fake();f.setNextFill("1.00");
   const bid=(1-Number(ask)).toFixed(4);
   f.setBook(mirrored?{yes_dollars:[[bid,"1.00"]]}:{no_dollars:[[bid,"1.00"]]});
   const flip=q=>mirrored?q:{...q,yesBid:10000-q.yesAsk,yesAsk:10000-q.yesBid};
   await assert.rejects(enter({...base,hitPrior:flip(hitPrior),hit:flip(hit),prior:flip(prior),entry:flip(entry),
    mirrored,wagerCents:100,kalshi:f.kalshi}),new RegExp(expected));
   assert.equal(f.writes.length,0);
  }
 }
});
test("market close during position lookup cannot send an exit",async()=>{
 const f=fake();const p=await enter({...base,kalshi:f.kalshi});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-2.00"}]);
 const q={...exitQuote,observedAt:close-100};
 let n=0;
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:q,attempt:1,now:()=>++n<3?close-50:close+1}),/PATTERN_MARKET_CLOSED/);
 assert.equal(f.writes.length,1);
});

test("slow-bulk IOC no price cap; count and percent-of-equity budget capped",async()=>{
 const f=fake();f.setNextFill("2.00");
 const args={...base,wagerCents:2400,percent:10,anchorCents:8000,requireFunded:true,
   marketFunds:async()=>({equityCents:8000,cashCents:8000,exchangeCashCents:8000})};
 const r=await enter({...args,kalshi:f.kalshi});
 assert.equal(r.limitUnits,9900);
 assert.equal(r.budgetCents,800); // 10% of $80 equity
 assert.equal(r.receipt.requested,"19.00");
 assert.equal(f.writes[0].price,"0.0100"); // NO no-limit
 assert.equal(f.writes[0].time_in_force,"immediate_or_cancel");
 const g=fake();g.setNextFill("19.00");g.setBook({yes_dollars:[["0.32","200.00"]],no_dollars:[["0.67","200.00"]]}); // NO ask 6800: buys
 const gr=await enter({...args,kalshi:g.kalshi});
 assert.equal(gr.limitUnits,9900);assert.equal(g.writes.length,1);
});

test("slow-bulk book fetch begins while funds are pending, no-limit remains",async()=>{
 const f=fake();f.setNextFill("1.00");
 let release;const pending=new Promise(resolve=>{release=resolve;});
 let books=0;
 const promise=enter({...base,anchorCents:2000,wagerCents:1000,percent:10,marketFunds:()=>pending,
  kalshi:(method,path,body)=>{if(path.startsWith("/markets/orderbooks?"))books++;return f.kalshi(method,path,body);}});
 assert.equal(books,1);assert.equal(f.writes.length,0);
 release({equityCents:2000,cashCents:2000,exchangeCashCents:2000});
 const result=await promise;
 assert.equal(books,1);assert.equal(result.limitUnits,9900);assert.equal(f.writes.length,1);
});

test("reverse sell re-checks live bid exists; bounce above 40c still sells (trail)",async()=>{
 const f=fake();const p=await enter({...base,kalshi:f.kalshi});
 f.setPositions([{ticker,exchange_index:2,position_fp:"-2.00"}]);
 // Signed quote NO bid 3500, live book NO bid 4500: trail sell fills.
 f.setBook({yes_dollars:[["0.54","200.00"]],no_dollars:[["0.45","200.00"]]});
 const bounce=await exit({kalshi:f.kalshi,position:p,quote:exitQuote,attempt:1,now:()=>exitQuote.observedAt+100});
 assert.equal(bounce.receipt.filled,"2.00");assert.equal(f.writes.length,2);
 // Live bid gone entirely: no sell either.
 f.setBook({yes_dollars:[["0.64","200.00"]],no_dollars:[]});
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:exitQuote,attempt:2,now:()=>exitQuote.observedAt+100}),/PATTERN_EXIT_NO_BID/);
 assert.equal(f.writes.length,2);
 // Live bid back sells with bid-3c floor, reduce-only.
 f.setBook({yes_dollars:[["0.59","200.00"]],no_dollars:[["0.40","200.00"]]});
 const sale=await exit({kalshi:f.kalshi,position:p,quote:exitQuote,attempt:3,now:()=>exitQuote.observedAt+100});
 assert.equal(sale.receipt.filled,"2.00");
 assert.equal(f.writes[2].price,"0.6800");assert.equal(f.writes[2].reduce_only,true);
});
test("order transport failure is uncertain, definite rejection stays definite",async()=>{
 const f=fake();
 const timeout=(method,path,body)=>method==="POST"
  ?Promise.reject(Object.assign(new Error("The operation was aborted due to timeout"),{name:"TimeoutError"}))
  :f.kalshi(method,path,body);
 await assert.rejects(enter({...base,kalshi:timeout}),/PATTERN_ORDER_UNCERTAIN/);
 const rejected=(method,path,body)=>method==="POST"
  ?Promise.reject(Object.assign(new Error("KALSHI_ORDER_REJECTED_400_INVALID_ORDER"),{status:400}))
  :f.kalshi(method,path,body);
 await assert.rejects(enter({...base,kalshi:rejected}),/KALSHI_ORDER_REJECTED_400_INVALID_ORDER/);
 const unknown=(method,path,body)=>method==="POST"
  ?Promise.reject(Object.assign(new Error("KALSHI_ORDER_UNKNOWN_503_SERVICE_UNAVAILABLE"),{status:502}))
  :f.kalshi(method,path,body);
 await assert.rejects(enter({...base,kalshi:unknown}),/PATTERN_ORDER_UNCERTAIN/);
});
test("invalid risk params and malformed upstream shapes are specific, never generic 500s",async()=>{
 const f=fake();
 await assert.rejects(enter({...base,kalshi:f.kalshi,anchorCents:undefined}),/PATTERN_INVALID_RISK_PARAMS/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,wagerCents:-5}),/PATTERN_INVALID_RISK_PARAMS/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,entry:null}),/PATTERN_NOT_MATCHED_QUOTE_SHAPE/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,
  marketFunds:async()=>({equityCents:100,cashCents:200,exchangeCashCents:200})}),/PATTERN_INVALID_RISK_STATE/);
 assert.equal(f.writes.length,0);
 const badPositions=(method,path,body)=>path.startsWith("/portfolio/positions")
  ?Promise.resolve({market_positions:[{ticker,exchange_index:2,position_fp:"oops"}],cursor:""})
  :f.kalshi(method,path,body);
 await assert.rejects(enter({...base,kalshi:badPositions}),/POSITIONS_INCOMPLETE/);
 const p=await enter({...base,kalshi:f.kalshi});
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:null,attempt:1,now:()=>entryAt}),/INVALID_PATTERN_EXIT/);
 await assert.rejects(exit({kalshi:f.kalshi,position:{},quote:exitQuote,attempt:1,now:()=>exitQuote.observedAt}),/INVALID_PATTERN_EXIT/);
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:{...exitQuote,yesBid:6600,yesAsk:6400},attempt:1,now:()=>exitQuote.observedAt}),/INVALID_PATTERN_EXIT/);
 assert.equal(bookSample({yes_dollars:[["oops","1.00"]],no_dollars:[["0.49","1.00"]]}),null);
 assert.equal(exitBookSample({no_dollars:[["oops","1.00"]]},"NO"),null);
});
