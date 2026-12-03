"use strict";
const test=require("node:test"),a=require("node:assert/strict");
const {orderPayload,conservativeBudget,confirmedIOC,reconcileFills}=require("../lib/kalshi-pattern-execution");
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
