"use strict";
const test=require("node:test"),a=require("node:assert/strict");
const {executionLimit,orderPayload,conservativeBudget,confirmedIOC,confirmedResting,reconcileFills}=require("../lib/kalshi-pattern-execution");
const base={ticker:"KXSOL15M-TEST",count:"3.00",limit:"0.2300",clientId:"client-test-001",exchangeIndex:2};
test("all four V2 directions; exits are reduce-only IOC",()=>{
 for(const [side,action,book,price] of [["YES","BUY","bid","0.2300"],["NO","BUY","ask","0.7700"],["YES","SELL","ask","0.2300"],["NO","SELL","bid","0.7700"]]){
  const p=orderPayload({...base,side,action});
  a.equal(p.side,book);a.equal(p.price,price);a.equal(p.reduce_only,action==="SELL");a.equal(p.time_in_force,"immediate_or_cancel");
  a.equal(p.exchange_index,2);
 }
 a.throws(()=>orderPayload({...base,side:"YES",action:"SELL",count:"0.00"}));
 a.throws(()=>orderPayload({...base,side:"NO",action:"BUY",ticker:"KXADA15M-TEST"}));
});
test("risk cap, drawdown, cash, open-position exclusion",()=>{
 const b={equityCents:100000,cashCents:100000,exchangeCashCents:100000,anchorCents:100000,wagerCents:30000,openExposureCents:0};
 a.deepEqual(conservativeBudget(b),{locked:false,budgetCents:30000,maxCount:272});
 a.equal(conservativeBudget({...b,equityCents:50000,cashCents:50000,exchangeCashCents:50000}).locked,true);
 a.equal(conservativeBudget({...b,openExposureCents:1}).maxCount,0);
 a.equal(conservativeBudget({...b,exchangeCashCents:400}).maxCount,3);
 a.equal(conservativeBudget({...b,limitUnits:5000}).maxCount,500);
 a.equal(conservativeBudget({...b,equityCents:1000000,cashCents:1000000,exchangeCashCents:1000000,anchorCents:800000,wagerCents:240000}).budgetCents,60000);
});
test("actual fill quantity, prices, fees and partial IOC; reject inconsistent fills",()=>{
 const p=orderPayload({...base,side:"NO",action:"SELL"});
 const rc=confirmedIOC({order_id:"order1",client_order_id:p.client_order_id,fill_count:"1.25",remaining_count:"0.00"},p);
 const f={fill_id:"fill1",order_id:"order1",ticker:p.ticker,book_side:"bid",count_fp:"1.25",yes_price_dollars:"0.7700",fee_cost:"0.0100"};
 a.deepEqual(reconcileFills([f],p,rc,"NO"),{quantity:"1.25",notionalMicros:287500,feeMicros:10000});
 a.throws(()=>reconcileFills([],p,rc,"NO"));
 a.throws(()=>reconcileFills([f,f],p,rc,"NO"));
 a.throws(()=>reconcileFills([{...f,book_side:"ask"}],p,rc,"NO"));
 a.throws(()=>confirmedIOC({order_id:"order1",client_order_id:p.client_order_id,fill_count:"1.25",remaining_count:"1.75"},p));
});

test("delayed fill history and precise fees are not treated as an ambiguous purchase",()=>{
 const p=orderPayload({...base,side:"NO",action:"BUY",limit:"0.5100",count:"10.00"});
 const rc=confirmedIOC({order_id:"order-bnb",client_order_id:p.client_order_id,fill_count:"10.00",remaining_count:"0.00"},p);
 a.equal(rc.requested,"10.00");
 a.throws(()=>reconcileFills([],p,rc,"NO"),/FILL_HISTORY_PENDING/);
 const row={fill_id:"f1",order_id:rc.orderId,ticker:p.ticker,exchange_index:2,outcome_side:"no",action:"buy",count_fp:"10.00",no_price_dollars:"0.5000",fee_cost:"0.175001"};
 a.deepEqual(reconcileFills([row],p,rc,"NO"),{quantity:"10.00",notionalMicros:5000000,feeMicros:175001});
 a.throws(()=>reconcileFills([{...row,exchange_index:1}],p,rc,"NO"),/FILL_IDENTITY_MISMATCH/);
 a.throws(()=>reconcileFills([{...row,no_price_dollars:"0.5200"}],p,rc,"NO"),/FILL_LIMIT_MISMATCH/);
 a.throws(()=>reconcileFills([{...row,action:"sell"}],p,rc,"NO"),/FILL_SIDE_MISMATCH/);
 a.throws(()=>reconcileFills([{...row,count_fp:"11.00"}],p,rc,"NO"),/FILL_COUNT_MISMATCH/);
});

test("IOC entry accepts a confirmed partial fill but rejects unresolved remainder or excess fill",()=>{
 const p=orderPayload({...base,side:"YES",action:"BUY"});
 const raw={order_id:"entry",client_order_id:p.client_order_id,remaining_count:"0.00"};
 a.equal(confirmedIOC({...raw,fill_count:"3.00"},p).filled,"3.00");
 a.equal(confirmedIOC({...raw,fill_count:"0.00"},p).filled,"0.00");
 a.equal(confirmedIOC({...raw,fill_count:"1.25"},p).filled,"1.25");
 a.throws(()=>confirmedIOC({...raw,fill_count:"1.25",remaining_count:"1.75"},p),/ORDER_STATUS_UNCERTAIN/);
 a.throws(()=>confirmedIOC({...raw,fill_count:"3.01"},p),/ORDER_STATUS_UNCERTAIN/);
});

test("three-cent tolerance stays within bounds and preserves valid observed extreme prices",()=>{
 a.equal(executionLimit(5000,"BUY"),5300);
 a.equal(executionLimit(5000,"SELL"),4700);
 a.equal(executionLimit(9850,"BUY"),9900);
 a.equal(executionLimit(150,"SELL"),100);
 a.equal(executionLimit(9990,"BUY"),9990);
 a.equal(executionLimit(10,"SELL"),10);
 for(let px=1;px<10000;px++){
  const buy=executionLimit(px,"BUY"),sell=executionLimit(px,"SELL");
  a.ok(buy>=px&&buy-px<=300&&buy<=9999);
  a.ok(sell<=px&&px-sell<=300&&sell>=1);
 }
 const budget=conservativeBudget({equityCents:100000,cashCents:100000,exchangeCashCents:100000,anchorCents:100000,wagerCents:30000,openExposureCents:0,limitUnits:executionLimit(5000,"BUY")});
 a.ok(budget.maxCount*6300<=budget.budgetCents*100);
});

 test("manual stake is user-defined, never rounded up to a whole contract or capped by equity percentage",()=>{
 const b={equityCents:10000,cashCents:10000,exchangeCashCents:10000,anchorCents:10000,openExposureCents:0,limitUnits:6000,manual:true};
 a.deepEqual(conservativeBudget({...b,wagerCents:30}),{locked:false,budgetCents:30,maxCount:0});
 a.equal(conservativeBudget({...b,wagerCents:6000}).budgetCents,6000);
 a.equal(conservativeBudget({...b,wagerCents:12000}).budgetCents,10000);
 });

test("direct entry uses only affordable 2c headroom and never loses contract count",()=>{
 const {directEntryLimit}=require("../lib/kalshi-pattern-execution");
 const b={equityCents:10000,cashCents:10000,exchangeCashCents:10000,anchorCents:10000,openExposureCents:0,manual:true,feeReserveUnits:200};
 for(const [stake,ask,count,limit] of [[24,2000,1,2200],[22,2000,1,2000],[24,2150,1,2200],[25,2300,1,2300],[44,2000,2,2000],[48,2000,2,2200],[43,2000,1,2200],[24,2400,0,0]]){
  const budget=conservativeBudget({...b,wagerCents:stake,limitUnits:ask});
  a.equal(budget.maxCount,count);
  if(count){a.equal(directEntryLimit(ask,budget),limit);a.ok(count*(limit+200)<=stake*100);}
 }
 for(let stake=22;stake<=80;stake++)for(let ask=2000;ask<10000;ask+=17){
  const budget=conservativeBudget({...b,wagerCents:stake,limitUnits:ask});
  if(budget.maxCount===0)continue;
  const limit=directEntryLimit(ask,budget);
  a.ok(limit>=ask&&limit<=ask+200&&limit<10000);
  a.ok(budget.maxCount*(limit+200)<=budget.budgetCents*100);
 }
});

test("live 2026-12-19 INVALID_PRICE: limits snap to Kalshi tick (0.1c tails, whole cents 10-90c)",()=>{
 // Buyback NO entry 8.7c + 2c cushion = 10.7c limit was rejected.
 a.equal(orderPayload({...base,side:"NO",action:"BUY",limit:"0.1070"}).price,"0.9000"); // NO pays <=10c
 a.equal(orderPayload({...base,side:"YES",action:"BUY",limit:"0.1070"}).price,"0.1000");
 // 89.99c cap was also off-tick.
 a.equal(orderPayload({...base,side:"YES",action:"BUY",limit:"0.8999"}).price,"0.8900");
 a.equal(orderPayload({...base,side:"NO",action:"BUY",limit:"0.8999"}).price,"0.1100"); // NO pays <=89c
 // Valid tail prices unchanged.
 a.equal(orderPayload({...base,side:"NO",action:"BUY",limit:"0.0990"}).price,"0.9010");
 a.equal(orderPayload({...base,side:"YES",action:"BUY",limit:"0.0570"}).price,"0.0570");
});

test("resting maker payload: GTC post-only expiration, YES 0.30 bid / NO 0.70 ask",()=>{
 const exp=1767225600;
 const yes=orderPayload({ticker:"KXBTC15M-TEST",side:"YES",action:"BUY",count:"833.00",
   limit:"0.3000",clientId:"client-test-001",exchangeIndex:0,resting:true,expirationTimeSec:exp});
 a.deepEqual(yes,{ticker:"KXBTC15M-TEST",client_order_id:"client-test-001",side:"bid",
   count:"833.00",price:"0.3000",time_in_force:"good_till_canceled",post_only:true,
   expiration_time:exp,self_trade_prevention_type:"taker_at_cross",
   cancel_order_on_pause:true,reduce_only:false,exchange_index:0});
 const no=orderPayload({ticker:"KXBTC15M-TEST",side:"NO",action:"BUY",count:"10.00",
   limit:"0.3000",clientId:"client-test-001",exchangeIndex:0,resting:true,expirationTimeSec:exp});
 a.equal(no.side,"ask");a.equal(no.price,"0.7000");a.equal(no.post_only,true);
 // IOC default unchanged: no post_only/expiration fields.
 const ioc=orderPayload({...base,side:"YES",action:"BUY"});
 a.equal(ioc.time_in_force,"immediate_or_cancel");
 a.equal("post_only"in ioc,false);a.equal("expiration_time"in ioc,false);
 // Resting sell / missing expiration are never authorized.
 a.throws(()=>orderPayload({...base,side:"YES",action:"SELL",resting:true,expirationTimeSec:exp}));
 a.throws(()=>orderPayload({...base,side:"YES",action:"BUY",resting:true}));
});

test("confirmedResting: partial/zero fill with remaining, rejects inconsistency",()=>{
 const order=orderPayload({ticker:"KXBTC15M-TEST",side:"YES",action:"BUY",count:"10.00",
   limit:"0.3000",clientId:"client-test-001",exchangeIndex:0,resting:true,expirationTimeSec:1767225600});
 a.deepEqual(confirmedResting({order:{order_id:"o-1",client_order_id:"client-test-001",
   fill_count:"0.00",remaining_count:"10.00",status:"resting"}},order),
  {orderId:"o-1",clientId:"client-test-001",filled:"0.00",remaining:"10.00",
   requested:"10.00",resting:true,status:"resting"});
 a.equal(confirmedResting({order_id:"o-1",client_order_id:"client-test-001",
   fill_count:"10.00",remaining_count:"0.00",status:"executed"},order).resting,false);
 a.throws(()=>confirmedResting({order_id:"o-1",client_order_id:"client-test-001",
   fill_count:"3.00",remaining_count:"6.00",status:"resting"},order),/ORDER_STATUS_UNCERTAIN/);
 a.throws(()=>confirmedResting({order_id:"o-1",client_order_id:"client-test-001",
   fill_count:"0.00",remaining_count:"10.00",status:"pending"},order),/ORDER_STATUS_UNCERTAIN/);
});
