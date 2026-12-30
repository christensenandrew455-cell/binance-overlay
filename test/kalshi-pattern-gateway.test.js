"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {matchesEvidence}=require("../lib/kalshi-pattern-schedule");
const {enter,exit,fills,bookSample,exitBookSample,liveBookSample,
  submitResting,cancelResting,verifyOrder}=require("../lib/kalshi-pattern-gateway");
const {RULE_ID}=require("../lib/kalshi-deadzone");
const closeTime="2026-12-02T20:15:00Z",close=Date.parse(closeTime),entryAt=close-149000;
const ticker="KXBTC15M-TEST";
// Leave-10 YES: hit10 cross, prior 9c, entry leaves to 14.3c at 149s left.
const hitPrior={ticker,closeTime,exchangeIndex:2,observedAt:close-660000,yesBid:1400,yesAsk:1500};
const hit={ticker,closeTime,exchangeIndex:2,observedAt:close-659000,yesBid:900,yesAsk:1000};
const prior={ticker,closeTime,exchangeIndex:2,observedAt:close-150000,yesBid:800,yesAsk:900};
const entry={ticker,closeTime,exchangeIndex:2,observedAt:entryAt,yesBid:1330,yesAsk:1430};
const funds=async()=>({equityCents:100000,cashCents:100000,exchangeCashCents:100000});
function fake(){
 const writes=[];let positions=[],fillRows=[],nextFill=null;
 return {writes,setNextFill:q=>{nextFill=q;},setPositions:p=>{positions=p;},setFills:f=>{fillRows=f;},
  async kalshi(method,path,body){
   if(method==="GET"&&path.startsWith("/portfolio/positions"))return {market_positions:positions,cursor:""};
   if(method==="GET"&&path.startsWith("/portfolio/fills"))return {fills:fillRows,cursor:""};
   if(method==="GET"&&path.startsWith("/portfolio/orders?"))return {orders:[],cursor:""};
   if(method==="DELETE"&&path.startsWith("/portfolio/events/orders/")){writes.push([method,path]);return {};}
   if(method==="POST"&&path==="/portfolio/events/orders"){
    writes.push(body);
    const requested=Number(body.count),filled=nextFill===null?requested:Number(nextFill);
    return {order_id:"order-000"+writes.length,client_order_id:body.client_order_id,
      fill_count:filled.toFixed(2),remaining_count:"0.00",status:"executed"};
   }
   throw Error("unexpected path "+method+" "+path);
  }};
}
const {BtcSeries}=require("../lib/kalshi-btc");
function passingBtc(dir=1){const b=new BtcSeries();
  for(let t=close-1200000;t<=close-140000;t+=1000)
    b.push(t,100000+dir*((t-(close-1200000))/1000)*0.01);
  return b;}
function fallingBtc(){const b=new BtcSeries();
  for(let t=close-600000;t<=close;t+=1000)b.push(t,100050-((t-(close-600000))/1000)*0.1);
  return b;}
const base={marketFunds:funds,hitPrior,hit,prior,entry,id:RULE_ID,mirrored:false,
  markUnits:1430,cycle:1,percent:5,anchorCents:6000,wagerCents:300,
  btc:passingBtc(),targetUsd:100000,now:()=>entryAt+1000};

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

test("enter places IOC limit-99c buy at ask, filled receipt",async()=>{
 const f=fake();
 const p=await enter({...base,kalshi:f.kalshi});
 assert.equal(f.writes.length,1);
 const order=f.writes[0];
 assert.equal(order.side,"bid");assert.equal(order.price,"0.9900");
 assert.equal(order.count,"20.00"); // floor(300/14.3)
 assert.equal(order.time_in_force,"immediate_or_cancel");
 assert.equal(order.post_only,undefined);
 assert.equal(order.reduce_only,false);
 assert.equal(p.limitUnits,9900);assert.equal(p.resting,false);
 assert.equal(p.receipt.filled,"20.00");assert.equal(p.receipt.remaining,"0.00");
 assert.equal(p.classification.eligible,true);
 assert.equal(p.classification.hit20AtMs,close-659000);
 assert.equal(p.classification.hit40AtMs,entryAt);
 // Later fills reconcile against the resting receipt.
 f.setFills([{fill_id:"buy1",ticker,order_id:"order-0001",book_side:"bid",
   count_fp:"20.00",yes_price_dollars:"0.1430",fee_cost:"0.0000"}]);
 assert.deepEqual(await fills(f.kalshi,p),{quantity:"20.00",notionalMicros:2860000,feeMicros:0});
});

test("enter NO side: ask-side price 0.0100",async()=>{
 const flip=q=>({...q,yesBid:10000-q.yesAsk,yesAsk:10000-q.yesBid});
 const f=fake();
 const p=await enter({...base,kalshi:f.kalshi,mirrored:true,btc:passingBtc(-1),
   hitPrior:flip(hitPrior),hit:flip(hit),prior:flip(prior),entry:flip(entry)});
 assert.equal(p.rule.side,"NO");
 assert.equal(f.writes[0].side,"ask");assert.equal(f.writes[0].price,"0.0100");
});

test("sizing: percent stake caps wager, $304 cap, floor(stake/ask)",async()=>{
 const f=fake();
 const p=await enter({...base,kalshi:f.kalshi,wagerCents:30400,
   marketFunds:async()=>({equityCents:100000,cashCents:100000,exchangeCashCents:100000})});
 assert.equal(p.budgetCents,5000);assert.equal(f.writes[0].count,"349.00");
 const g=fake();
 const p2=await enter({...base,kalshi:g.kalshi,wagerCents:30400,percent:10,
   marketFunds:async()=>({equityCents:10000000,cashCents:10000000,exchangeCashCents:10000000})});
 assert.equal(p2.budgetCents,30400);assert.equal(g.writes[0].count,"2125.00");
 await assert.rejects(enter({...base,kalshi:fake().kalshi,wagerCents:30401}),
   /PATTERN_INVALID_RISK_PARAMS/);
 await assert.rejects(enter({...base,kalshi:fake().kalshi,wagerCents:10}),
   /PATTERN_INVALID_RISK_PARAMS/);
});

test("blocked/stale/crossed entries do not submit",async()=>{
 const f=fake();
 await assert.rejects(enter({...base,kalshi:f.kalshi,now:()=>entryAt+6001}),/PATTERN_QUOTE_STALE/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,id:91}),/PATTERN_NOT_MATCHED_RULE/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,markUnits:3975}),/PATTERN_NOT_MATCHED_MARK/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,
   entry:{...entry,yesBid:900,yesAsk:1000},markUnits:1000}),/PATTERN_NOT_MATCHED_ENTRY_NOT_LEAVE/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,
   prior:{...prior,yesBid:1100,yesAsk:1200}}),/PATTERN_NOT_MATCHED_PRIOR_NOT_LE_10/);
 await assert.rejects(enter({...base,kalshi:f.kalshi,
   prior:{...prior,observedAt:close-151000},
   entry:{...entry,observedAt:close-150001},now:()=>close-150000}),
   /PATTERN_NOT_MATCHED_NOT_IN_WINDOW/);
 f.setPositions([{ticker,exchange_index:2,position_fp:"1.00"}]);
 await assert.rejects(enter({...base,kalshi:f.kalshi}),/OPEN_POSITION_EXISTS/);
 assert.equal(f.writes.length,0);
});

test("requireFunded: destination cash must cover count*ask",async()=>{
 const f=fake();
 await assert.rejects(enter({...base,kalshi:f.kalshi,requireFunded:true,
   marketFunds:async()=>({equityCents:100000,cashCents:100000,exchangeCashCents:285})}),
   /PATTERN_FUNDING_REQUIRED/);
 assert.equal(f.writes.length,0);
 const p=await enter({...base,kalshi:f.kalshi,requireFunded:true,
   marketFunds:async()=>({equityCents:100000,cashCents:100000,exchangeCashCents:286})});
 assert.equal(p.receipt.filled,"20.00");
});

test("exit: sell at bid<=7c only if EMA falling; filters/cutoff block enter",async()=>{
 const f=fake();
 const p=await enter({...base,kalshi:f.kalshi});
 f.setPositions([{ticker,exchange_index:2,position_fp:"20.00"}]);
 const sellQuote={ticker,closeTime,exchangeIndex:2,observedAt:close-60000,yesBid:700,yesAsk:800};
 // EMA rising (passingBtc rises): no sell
 await assert.rejects(exit({kalshi:f.kalshi,position:p,quote:sellQuote,attempt:1,
   btc:passingBtc(),targetUsd:100000,now:()=>close-59000}),/PATTERN_EXIT_EMA_NOT_FALLING/);
 // bid above 7c: no sell
 await assert.rejects(exit({kalshi:f.kalshi,position:p,
   quote:{...sellQuote,yesBid:800,yesAsk:900},attempt:1,
   btc:fallingBtc(),targetUsd:100000,now:()=>close-59000}),/PATTERN_EXIT_NOT_AT_7C/);
 const r=await exit({kalshi:f.kalshi,position:p,quote:sellQuote,attempt:1,
   btc:fallingBtc(),targetUsd:100000,now:()=>close-59000});
 assert.equal(r.reason,"SELL7_EMA10_FALLING");
 assert.equal(f.writes.length,2); // buy + sell
 // enter blocked by filter + cutoff
 await assert.rejects(enter({...base,kalshi:fake().kalshi,btc:new BtcSeries()}),
   /PATTERN_FILTERED_BTC_DATA_MISSING/);
 await assert.rejects(enter({...base,kalshi:fake().kalshi,dailyNetCents:200000}),
   /PATTERN_DAILY_PROFIT_CUTOFF_2000/);
});

test("exit-only bid does not require an opposite book",()=>{
 assert.deepEqual(exitBookSample({yes_dollars:[["0.52","19.89"]]},"YES"),{yesBid:5200,yesAsk:10000});
 assert.deepEqual(exitBookSample({no_dollars:[["0.52","19.89"]]},"NO"),{yesBid:0,yesAsk:4800});
 assert.equal(exitBookSample({yes_dollars:[["0.52","19.89"]]},"NO"),null);
 assert.equal(bookSample({no_dollars:[["0.52","19.89"]]}),null);
});

test("live entry quotes preserve one real ask and reject unavailable or invalid books",()=>{
 assert.deepEqual(liveBookSample({yes_dollars:[["0.90","1.00"]],no_dollars:[]}),{quote:{yesBid:9000,yesAsk:10000}});
 assert.deepEqual(liveBookSample({yes_dollars:[],no_dollars:[["0.80","2.00"]]}),{quote:{yesBid:0,yesAsk:2000}});
 assert.deepEqual(liveBookSample({yes_dollars:[],no_dollars:[]}),{reason:"NO_EXECUTABLE_ASK"});
 assert.deepEqual(liveBookSample({yes_dollars:[["0.90","0.00"]]}),{reason:"NO_EXECUTABLE_ASK"});
 assert.deepEqual(liveBookSample({yes_dollars:[["0.60","1.00"]],no_dollars:[["0.40","1.00"]]}),{reason:"CROSSED_BOOK"});
 assert.deepEqual(liveBookSample({yes_dollars:[["oops","1.00"]]}),{reason:"INVALID_BOOK_SCHEMA"});
 assert.equal(bookSample({yes_dollars:[["0.90","1.00"]]}),null);
});

test("submitResting unknown outcome verifies resting order by client id",async()=>{
 const order={ticker,client_order_id:"abc123abc123",side:"bid",count:"10.00",
   price:"0.3000",time_in_force:"good_till_canceled",post_only:true,
   expiration_time:Math.floor(close/1000),exchange_index:2};
 const kalshi=async(method,path)=>{
   if(method==="POST")throw Object.assign(new Error("KALSHI_ORDER_UNKNOWN_NETWORK"),{status:502});
   if(path.startsWith("/portfolio/orders?"))return{cursor:"",orders:[
     {ticker,order_id:"order-9999",client_order_id:"abc123abc123",status:"resting",
      fill_count_fp:"3.00",remaining_count_fp:"7.00"}]};
   throw Error("unexpected "+path);
 };
 const receipt=await submitResting(kalshi,order);
 assert.equal(receipt.orderId,"order-9999");
 assert.equal(receipt.filled,"3.00");assert.equal(receipt.remaining,"7.00");
 assert.equal(receipt.resting,true);assert.equal(receipt.verified,true);
 // IOC-style verify (allowResting off) still refuses a resting order.
 await assert.rejects(verifyOrder(kalshi,order),/PATTERN_ORDER_UNCERTAIN/);
});

test("cancelResting issues DELETE on the order",async()=>{
 const f=fake();
 const r=await cancelResting(f.kalshi,"order-0001",2);
 assert.equal(r.canceled,true);
 assert.deepEqual(f.writes[0],["DELETE","/portfolio/events/orders/order-0001?exchange_index=2"]);
 await assert.rejects(cancelResting(f.kalshi,"bad id!"),/INVALID_ORDER_ID/);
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
 assert.equal(bookSample({yes_dollars:[["oops","1.00"]],no_dollars:[["0.49","1.00"]]}),null);
 assert.equal(exitBookSample({no_dollars:[["oops","1.00"]]}, "NO"),null);
});
