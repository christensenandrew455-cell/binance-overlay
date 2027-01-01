"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {PatternBooks,sampleFor,managedCycleOf}=require("../lib/kalshi-pattern-live-stream");
const btc="KXBTC15M-TEST",eth="KXETH15M-TEST";
const snap=(ticker,seq,yes,no)=>({type:"orderbook_snapshot",sid:7,seq,msg:{market_ticker:ticker,yes_dollars_fp:yes,no_dollars_fp:no}});
const delta=(ticker,seq,side,price,amount)=>({type:"orderbook_delta",sid:7,seq,msg:{market_ticker:ticker,side,price_dollars:price,delta_fp:amount}});
test("one subscription preserves interleaved market deltas and replacement snapshots",()=>{
 const b=new PatternBooks([btc,eth]);
 assert.equal(b.apply(snap(btc,2,[["0.90","1.00"]],[])).no,"0.1000");
 b.apply(snap(eth,3,[],[["0.90","1.00"]]));
 b.apply(delta(btc,4,"yes","0.80","1.00"));
 const e=b.apply(delta(btc,5,"yes","0.90","-1.00"));
 assert.equal(e.no,"0.2000");
 assert.equal(b.apply(delta(eth,6,"no","0.90","-1.00")).yes,null);
 assert.equal(b.apply(snap(btc,7,[],[])).no,null);
 assert.throws(()=>b.apply(delta(eth,9,"no","0.50","1.00")),/SEQUENCE_GAP/);
});
test("signed observations never invent a missing ask or use pre-window and stale data",()=>{
 const close=Date.parse("2026-12-05T00:15:00Z");
 const c={ticker:btc,closeTime:new Date(close).toISOString(),exchangeIndex:0};
 const q={yes:null,no:"0.2000"};
 assert.equal(sampleFor(c,q,close-120001,close-120001,"id",1),null);
 const s=sampleFor(c,q,close-50000,close-50001,"id",2);
 assert.equal(s.yesBid,8000);assert.equal(s.yesAsk,10000);assert.equal(s.streamSeq,2);
 assert.equal(sampleFor(c,{yes:null,no:null},close-50000,close-50001,"id",3),null);
 assert.throws(()=>sampleFor(c,q,close-50000,close-52001,"id",4),/UPSTREAM_STALE/);
});

test("fresh snapshots are requested at both strategy boundaries",()=>{
 const {boundaryTimes}=require("../lib/kalshi-pattern-live-stream");
 const close=1000000;
 assert.deepEqual(boundaryTimes(close,close-135000),[close-120000,close-60000]);
 assert.deepEqual(boundaryTimes(close,close-90000),[close-60000]);
 assert.deepEqual(boundaryTimes(close,close-30000),[]);
});

test("omitted empty snapshot sides keep four-market subscription alive",()=>{
 const b=new PatternBooks([btc,eth]);
 const one=snap(btc,2,[["0.90","1.00"]],[]);
 delete one.msg.no_dollars_fp;
 assert.equal(b.apply(one).no,"0.1000");
 const other=snap(eth,3,[],[["0.90","2.00"]]);
 delete other.msg.yes_dollars_fp;
 assert.equal(b.apply(other).yes,"0.1000");
 assert.equal(b.apply({type:"ok",sid:7,seq:4,msg:{market_tickers:[btc,eth]}}),null);
 b.apply(delta(btc,5,"yes","0.80","1.00"));
 assert.equal(b.apply(delta(btc,6,"yes","0.90","-1.00")).no,"0.2000");
 const empty=snap(eth,7,[],[]);
 delete empty.msg.yes_dollars_fp;delete empty.msg.no_dollars_fp;
 assert.equal(b.apply(empty).yes,null);
 assert.throws(()=>b.apply(delta(btc,9,"yes","0.80","-1.00")),/SEQUENCE_GAP/);
});
test("missing timestamps never produce signed evidence",()=>{
 const close=1000000,c={ticker:btc,closeTime:new Date(close).toISOString(),exchangeIndex:0};
 assert.throws(()=>sampleFor(c,{yes:null,no:"0.20"},close-50000,undefined,"id",1),/MISSING_EXCHANGE_TIMESTAMP/);
});
test("crossed, locked and out-of-range books are never signed",()=>{
 const close=Date.parse("2026-12-05T00:15:00Z");
 const c={ticker:btc,closeTime:new Date(close).toISOString(),exchangeIndex:0};
 const at=close-50000;
 assert.equal(sampleFor(c,{yes:"0.4000",no:"0.6000"},at,at,"id",1),null); // locked
 assert.equal(sampleFor(c,{yes:"0.4000",no:"0.5000"},at,at,"id",2),null); // crossed
 assert.equal(sampleFor(c,{yes:"1.0000",no:null},at,at,"id",3),null);
 assert.equal(sampleFor(c,{yes:null,no:"1.0000"},at,at,"id",4),null);
 assert.equal(sampleFor(c,{yes:"0.0000",no:null},at,at,"id",5),null);
 assert.ok(sampleFor(c,{yes:"0.4100",no:"0.6000"},at,at,"id",6));
});

test("realistic first events: subscribed ack shapes then snapshot/delta accepted",()=>{
 const b=new PatternBooks([btc]);
 assert.equal(b.apply({type:"subscribed",id:1,msg:{channel:"orderbook_delta",sid:7}}),null);
 assert.equal(b.apply({type:"ok",id:2,msg:{}}),null);
 const q=b.apply(snap(btc,1,[["0.4000","100.00"],["0.0000","5.00"]],[["0.5900",100]]));
 assert.ok(q);assert.equal(q.yes,"0.4100");
 const d=b.apply(delta(btc,2,"yes","0.4100","10.00"));
 assert.ok(d);
 // replacement snapshot (get_snapshot ack + fresh snapshot, seq continues)
 assert.equal(b.apply({type:"ok",sid:7,seq:3,msg:{market_tickers:[btc]}}),null);
 const q2=b.apply(snap(btc,4,[["0.4200","50.00"]],[["0.5700","50.00"]]));
 assert.ok(q2);assert.equal(q2.yes,"0.4300");
});

test("slow-bulk fast arm integer cycle is not a managed cycle (build 990 regression)",()=>{
 const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
 const arm=new DeadZoneFastArm({claim:{ticker:"KXBTC15M-TEST",exchangeIndex:0,
   closeTime:new Date(Date.now()+900000).toISOString()},
   anchorCents:5000,wagerCents:50,percent:1,cycle:1,strategyVersion:require("../lib/kalshi-deadzone").VERSION,kalshi:async()=>({}),
   readFunds:async()=>({equityCents:5000,cashCents:5000,exchangeCashCents:5000})});
 assert.equal(arm.cycle,1);
 assert.equal(managedCycleOf(arm),null);
 assert.equal(managedCycleOf(null),null);
 assert.equal(managedCycleOf({cycle:2}),null);
 const managed={observe(){},expireCheckpoint(){},acceptInitial(){}};
 assert.equal(managedCycleOf({cycle:managed}),managed);
});

test("classified/filtered market audit continues to close (live 1121)",()=>{
 const {auditContinuation}=require("../lib/kalshi-pattern-live-stream");
 const close=1000000;
 // Phone stream off at classification, no arm left, before close:
 // stream must survive disconnect and chain audit-only on faults.
 const base={autonomousEnabled:true,now:close-180000,close,clientGone:true,hasArm:false};
 assert.equal(auditContinuation({...base,reason:"CLIENT_CLOSED"}).clientCloseContinues,true);
 for(const reason of ["STREAM_ROTATE","UPSTREAM_CLOSED","UPSTREAM_TIMEOUT","SEQUENCE_GAP"]){
   const d=auditContinuation({...base,reason});
   assert.equal(d.chain,true,reason);assert.equal(d.auditOnly,true,reason);
 }
 // At close it chains for rollover, not audit-only.
 const atClose=auditContinuation({...base,now:close,reason:"MARKET_CLOSED"});
 assert.equal(atClose.chain,true);assert.equal(atClose.auditOnly,false);
 assert.equal(atClose.clientCloseContinues,false);
 // STOP/session expiry never continues; non-autonomous unchanged.
 assert.equal(auditContinuation({...base,reason:"SESSION_EXPIRED"}).chain,false);
 assert.equal(auditContinuation({...base,autonomousEnabled:false,reason:"UPSTREAM_CLOSED"}).chain,false);
 assert.equal(auditContinuation({...base,autonomousEnabled:false,reason:"CLIENT_CLOSED"}).clientCloseContinues,false);
 // Armed stream still chains as trading, not audit-only.
 const armed=auditContinuation({...base,hasArm:true,reason:"UPSTREAM_CLOSED"});
 assert.equal(armed.chain,true);assert.equal(armed.auditOnly,false);
 // Phone-connected rotation with no arm: phone re-arms, no chain.
 assert.equal(auditContinuation({...base,clientGone:false,reason:"STREAM_ROTATE"}).chain,false);
});
