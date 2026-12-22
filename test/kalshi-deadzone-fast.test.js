"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const close=Date.now()+600000,closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime};
let seq=0;
const q=(yesBid,yesAsk,at)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:at??(close-500000+(seq++)*1000),streamId:"s",streamSeq:seq,yesBid,yesAsk});
// NO side: yesBid 7900 => NO ask 2100; yesBid 8000 => NO ask 2000 (hit);
// yesBid 6100 => NO ask 3900; yesBid 6000 => NO ask 4000 (buy cross).
function arm(extra={}){
  const calls=[];
  const a=new DeadZoneFastArm({claim,anchorCents:5000,wagerCents:100,percent:2,cycle:1,
    kalshi:async(method,path,body)=>{calls.push([method,path,body]);
      if(path.startsWith("/portfolio/positions"))return{market_positions:[]};
      return{order:{order_id:"o1",client_order_id:body.client_order_id,fill_count:"2.00",remaining_count:"0.00"}};},
    readFunds:async()=>({equityCents:5000,cashCents:5000,exchangeCashCents:5000}),...extra});
  return{a,calls};
}
test("server detects hit20 then fires buy on 40 cross, no funds fetch in trigger",async()=>{
  const{a,calls}=arm();a.start();
  await new Promise(r=>setTimeout(r,10));
  const before=calls.length;
  assert.equal(a.observe(q(7900,8000)),null);
  assert.equal(a.observe(q(8000,8100)),null); // NO hit 20
  assert.equal(a.side,"NO");
  assert.equal(a.observe(q(6100,6200)),null);
  const attempt=a.observe(q(6000,6100));
  assert.ok(attempt);assert.equal(attempt.rule.side,"NO");
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  assert.equal(record.limitUnits,9900); // no buy limit
  const posts=calls.filter(c=>c[0]==="POST");
  assert.equal(posts.length,1);
  assert.equal(calls[before][0],"POST"); // order first; balance refresh only after
  a.stop();
});
test("seeded arm (rotation/rebuy) fires without re-detecting hit",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit},cycle:2});
  assert.equal(a.observe(q(6100,6200)),null);
  const attempt=a.observe(q(5950,6050)); // NO ask 4050, within limit cushion
  assert.ok(attempt);
  const record=await a.submit(attempt);
  assert.equal(record.timing.serverArm,true);
  a.stop();
});
test("no buy limit: cross 40 ask 68 buys, no second fire",async()=>{
  const{a,calls}=arm();
  a.observe(q(7900,8000));a.observe(q(8000,8100));a.observe(q(6100,6200));
  const attempt=a.observe(q(3200,3300)); // NO ask 6800: buys wherever it is
  assert.ok(attempt);
  const record=await a.submit(attempt);
  assert.equal(record.limitUnits,9900);assert.equal(record.fillUnits,6800);
  const post=calls.find(c=>c[0]==="POST");
  assert.equal(post[2].price,"0.0100"); // NO side: yes price 100-99
  assert.equal(post[2].count,"2.00"); // count from trigger sizing, unchanged
  assert.equal(a.observe(q(3100,3200)),null); // one attempt
  a.stop();
});
test("cached open position blocks definite, unknown order outcome not definite",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit}});
  a.cache={positions:[{ticker:claim.ticker}],funds:{equityCents:1,cashCents:1,exchangeCashCents:1}};
  a.cacheAt=Date.now();
  a.observe(q(6100,6200));
  const attempt=a.observe(q(6000,6100));
  await assert.rejects(a.submit(attempt),e=>e.definite&&e.message==="OPEN_POSITION_EXISTS");
  a.stop();
});
test("expired-market position does not block; stale cache does not block",async()=>{
  const gateway=require("../lib/kalshi-pattern-gateway");
  const now=Date.parse("2026-12-18T19:39:00Z");
  const kalshi=async()=>({market_positions:[
    {ticker:"KXBTC15M-26DEC181430-30",position_fp:"1.00"},
    {ticker:"KXBTC15M-26DEC181445-45",position_fp:"0.00"}]});
  assert.equal((await gateway.accountPositions(kalshi,now)).length,0);
  const live=async()=>({market_positions:[{ticker:"KXBTC15M-26DEC181445-45",position_fp:"1.00"}]});
  assert.equal((await gateway.accountPositions(live,now)).length,1);
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit}});
  a.cache={positions:[{ticker:"X"}],funds:{equityCents:5000,cashCents:5000,exchangeCashCents:5000}};
  a.cacheAt=Date.now()-80000; // stale > TTL
  a.observe(q(6100,6200));
  const attempt=a.observe(q(6000,6100));
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  a.stop();
});
test("same-timestamp prior/entry cross proof accepted",async()=>{
  const dz=require("../lib/kalshi-deadzone");
  const t=close-500000;
  const s=(bid,ask,at,seq)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,observedAt:at,streamId:"s",streamSeq:seq,yesBid:bid,yesAsk:ask});
  const r=dz.evidenceWithReason(s(2100,2200,t,1),s(1900,2000,t,2),s(3800,3900,t+1000,3),s(3900,4000,t+1000,4),
    {id:95,mirrored:false,markUnits:4000,cycle:1,percent:1});
  assert.ok(r.rule,JSON.stringify(r));
});

test("seeded re-arm level-fires first sample in 40..42, refresh is positions-only with 429 backoff",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a,calls}=arm({seed:{side:"NO",hitPrior,hit},cycle:3});
  const attempt=a.observe(q(5950,6050)); // already crossed during rotation
  assert.ok(attempt&&attempt.levelSeed);
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  a.stop();
  let reads=0;const b=arm({kalshi:async()=>{reads++;throw Object.assign(new Error("KALSHI_RATE_LIMITED"),{status:429});}}).a;
  await b.refresh();await b.refresh();
  assert.equal(reads,1); // backoff: second refresh suppressed
  assert.ok(b.nextRefreshAt>Date.now());
  b.stop();
});

test("zero-fill receipt corrected from actual fills (live cycle7)",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const gateway=require("../lib/kalshi-pattern-gateway");
  const kalshi=async(method,path,body)=>{
    if(path.startsWith("/portfolio/positions"))return{market_positions:[]};
    if(method==="POST")return{order:{order_id:"o7",client_order_id:body.client_order_id,fill_count:"0.00",remaining_count:"0.00"}};
    if(path.startsWith("/portfolio/fills"))return{fills:[{fill_id:"f1",order_id:"o7",ticker:claim.ticker,exchange_index:0,
      book_side:"ask",count_fp:"1.00",yes_price_dollars:"0.6000",no_price_dollars:"0.4000",fee_cost:"0.016800"}],cursor:""};
    throw new Error("unexpected "+path);};
  const{a}=arm({seed:{side:"NO",hitPrior,hit},cycle:4,kalshi});
  a.observe(q(6100,6200));
  const record=await a.submit(a.observe(q(6000,6100)));
  assert.equal(record.receipt.filled,"1.00");
  assert.equal(record.receipt.zeroFillCorrected,true);
  a.stop();
});
test("uncertain order POST verified by client id; no match stays uncertain",async()=>{
  const gateway=require("../lib/kalshi-pattern-gateway");
  const order={ticker:claim.ticker,side:"ask",action:"buy",count:"1.00",price:"0.4200",
    client_order_id:"cid1",exchange_index:0,time_in_force:"immediate_or_cancel",reduce_only:false};
  const found=async(method,path)=>{
    if(method==="POST")throw Object.assign(new Error("KALSHI_ORDER_UNKNOWN_NETWORK"),{status:502});
    return{orders:[{order_id:"o9",client_order_id:"cid1",ticker:claim.ticker,status:"executed",
      fill_count_fp:"1.00",remaining_count_fp:"0.00"}],cursor:""};};
  const receipt=await gateway.submit(found,order);
  assert.equal(receipt.filled,"1.00");assert.equal(receipt.verified,true);
  const missing=async(method)=>{if(method==="POST")throw new Error("KALSHI_ORDER_UNKNOWN_NETWORK");
    return{orders:[],cursor:""};};
  await assert.rejects(gateway.submit(missing,order),/PATTERN_ORDER_UNCERTAIN/);
});

test("audit 2026-12-19: no-hit seed and oversize wager rejected",async()=>{
  const hitPrior=q(4900,5000),hit=q(4900,5000); // ask 50, never hit 20
  assert.throws(()=>arm({seed:{side:"YES",hitPrior,hit}}),/FAST_ARM_SEED/);
  assert.throws(()=>arm({wagerCents:1000000}),/FAST_ARM_PARAMS/);
});

test("zero-fill fills read lags: delayed re-read adopts hidden fill (live 2026-12-19 cycle3)",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  let fillReads=0;
  const kalshi=async(method,path,body)=>{
    if(path.startsWith("/portfolio/positions"))return{market_positions:[]};
    if(method==="POST")return{order:{order_id:"o8",client_order_id:body.client_order_id,fill_count:"0.00",remaining_count:"0.00"}};
    if(path.startsWith("/portfolio/fills")){fillReads++;
      if(fillReads===1)return{fills:[],cursor:""}; // lag: not posted yet
      return{fills:[{fill_id:"f2",order_id:"o8",ticker:claim.ticker,exchange_index:0,
        book_side:"ask",count_fp:"2.00",yes_price_dollars:"0.6000",no_price_dollars:"0.4000",fee_cost:"0.033600"}],cursor:""};}
    throw new Error("unexpected "+path);};
  const{a}=arm({seed:{side:"NO",hitPrior,hit},cycle:3,kalshi});
  a.observe(q(6100,6200));
  const record=await a.submit(a.observe(q(6000,6100)));
  assert.equal(record.receipt.filled,"2.00");
  assert.equal(record.receipt.zeroFillCorrected,true);
  assert.equal(fillReads,2);
  a.stop();
});
test("buyback arm: cross peak+2 fires, sizing by trigger, NO orientation",async()=>{
  const{a,calls}=arm({mode:"buyback",seed:{side:"YES",levelUnits:5800},cycle:2,wagerCents:200});
  assert.equal(a.observe(q(5600,5700)),null);
  const attempt=a.observe(q(5700,5800));
  assert.ok(attempt);assert.equal(attempt.rule.mode,"buyback");
  assert.equal(attempt.rule.triggerUnits,5800);
  const record=await a.submit(attempt);
  assert.equal(record.limitUnits,9900);assert.equal(record.peakUnits,5800);
  const post=calls.find(c=>c[0]==="POST");
  assert.equal(post[2].count,"3.00"); // floor(200*100/(6000+200))=3
  a.stop();
  // Gap past level fires (no limit): trigger 58 ask 62 buys.
  const b=arm({mode:"buyback",seed:{side:"YES",levelUnits:5800},cycle:3}).a;
  assert.equal(b.observe(q(5600,5700)),null);
  assert.ok(b.observe(q(6100,6200)));b.stop();
  // NO orientation: NO ask=10000-yesBid; level 58, entry NO 58 (yesBid4200)
  const d=arm({mode:"buyback",seed:{side:"NO",levelUnits:5800},cycle:5}).a;
  assert.equal(d.observe(q(4300,4400)),null); // NO ask 5700
  assert.ok(d.observe(q(4200,4300)));d.stop();
  // Stake too small for 1 contract at buyback limit: definite, no order
  const e=arm({mode:"buyback",seed:{side:"YES",levelUnits:8800},cycle:5,wagerCents:50});
  e.a.observe(q(8600,8700));
  const att2=e.a.observe(q(8700,8800));
  await assert.rejects(e.a.submit(att2),/PATTERN_BUDGET_UNAVAILABLE/);
  assert.equal(e.calls.filter(c=>c[0]==="POST").length,0);e.a.stop();
  // Level 9000 (peak 96 capped) valid; above cap rejected.
  assert.ok(arm({mode:"buyback",seed:{side:"YES",levelUnits:9000}}).a);
  assert.throws(()=>arm({mode:"buyback",seed:{side:"YES",levelUnits:9100}}),/FAST_ARM_SEED/);
});
test("buyback NO reset: falls 35, cross 40 no buy, cross peak+2 buys",async()=>{
  const{a}=arm({mode:"buyback",seed:{side:"YES",levelUnits:5200},cycle:2,wagerCents:200});
  assert.equal(a.observe(q(5000,5100)),null);
  assert.equal(a.observe(q(3400,3500)),null); // falls to 35
  assert.equal(a.levelUnits,5200); // NOT cancelled
  assert.equal(a.observe(q(3900,4000)),null); // cross 40: NO buy
  assert.equal(a.observe(q(4000,4100)),null);
  const attempt=a.observe(q(5100,5200)); // cross up 52 = peak50+2
  assert.ok(attempt);assert.equal(attempt.rule.mode,"buyback");
  assert.equal(attempt.rule.triggerUnits,5200);
  const record=await a.submit(attempt);
  assert.equal(record.limitUnits,9900);a.stop();
});
test("buys allowed last 2 minutes (Andrew 2026-12-22)",()=>{
  const{a}=arm({mode:"buyback",seed:{side:"YES",levelUnits:5200},cycle:2});
  const late={...q(5100,5200),observedAt:close-60000};
  assert.equal(a.observe({...q(5000,5100),observedAt:close-61000}),null);
  assert.ok(a.observe(late));a.stop();
});

test("rebuy arm: cross 40 fires no-limit, climbing marks rejected",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit,rebuyUnits:4000},cycle:9});
  assert.equal(a.observe(q(6100,6200)),null);
  const attempt=a.observe(q(6000,6100));
  assert.ok(attempt);assert.equal(attempt.rule.triggerUnits,4000);
  const record=await a.submit(attempt);
  assert.equal(record.limitUnits,9900);assert.equal(record.fillLog.triggerAskUnits,4000);assert.equal(record.fillLog.limitUnits,9900);
  a.stop();
  assert.throws(()=>arm({seed:{side:"NO",hitPrior,hit,rebuyUnits:4200}}),/FAST_ARM_SEED/);
});

test("autoBuybackArm: cross during sell round-trip fires at peak+2",async()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const calls=[];
  const kalshi=async(m,p,b)=>{calls.push([m,p,b]);
    return{order:{order_id:"b1",client_order_id:b.client_order_id,fill_count:"3.00",remaining_count:"0.00"}};};
  // Peak 72, buyback peak+2: level 74.
  const record={reason:"CHOP_TRAIL_SELL",receipt:{filled:"3.00"},rule:{side:"YES"},
    peakUnits:7200,qtyUnits:300,
    chop:{firstBuyAtMs:close-800000,crossings:13,above40:true,chopActive:true}};
  const bb=autoBuybackArm({claim,record,cycle:3,bounces:0,anchorCents:5000,
    wagerCents:234,percent:5,kalshi,prevSample:q(6700,6800)});
  assert.ok(bb);assert.equal(bb.cycle,4);assert.equal(bb.levelUnits,7400);
  assert.equal(bb.rebuyUnits,4000);assert.equal(bb.bounces,0); // peak>=48 reset
  // Price crosses up 74 during sell round-trip: fires, no limit.
  assert.equal(bb.observe(q(7100,7200)),null);
  const attempt=bb.observe(q(7300,7400));
  assert.ok(attempt);assert.equal(attempt.rule.mode,"buyback");
  const rec=await bb.submit(attempt);
  assert.equal(rec.limitUnits,9900);assert.equal(rec.receipt.filled,"3.00");
  assert.equal(calls.filter(c=>c[0]==="POST").length,1);
  assert.equal(bb.observe(q(7200,7300)),null); // one attempt, no double-buy
});
test("autoBuybackArm: gap past peak+2 still buys (no limit)",async()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async()=>({order:{order_id:"b",fill_count:"1.00",remaining_count:"0.00"}});
  const record={reason:"CHOP_TRAIL_SELL",receipt:{filled:"1.00"},rule:{side:"YES"},
    peakUnits:7200,qtyUnits:100,
    chop:{firstBuyAtMs:close-800000,crossings:3,above40:true,chopActive:true}};
  const bb=autoBuybackArm({claim,record,cycle:1,bounces:0,anchorCents:5000,
    wagerCents:100,percent:2,kalshi,prevSample:q(6700,6800)});
  assert.ok(bb.observe(q(7400,7500))); // cross up 74, ask 75: buys
});
test("autoBuybackArm: below 40 no reset, only peak",async()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async()=>({order:{order_id:"b",fill_count:"1.00",remaining_count:"0.00"}});
  // Peak 50: level peak+2=52.
  const record={reason:"CHOP_TRAIL_SELL",receipt:{filled:"1.00"},rule:{side:"YES"},
    peakUnits:5000,qtyUnits:100,
    chop:{firstBuyAtMs:close-800000,crossings:3,above40:true,chopActive:true}};
  const bb=autoBuybackArm({claim,record,cycle:2,bounces:0,anchorCents:5000,
    wagerCents:100,percent:2,kalshi,prevSample:q(4100,4200)});
  assert.equal(bb.levelUnits,5200);assert.equal(bb.rebuyUnits,4000);
  assert.equal(bb.observe(q(3800,3900)),null); // below 40: no cancel
  assert.equal(bb.levelUnits,5200);
  assert.equal(bb.observe(q(4000,4100)),null); // cross 40: NO buy
  const attempt=bb.observe(q(5100,5200)); // cross up peak+2
  assert.ok(attempt);assert.equal(attempt.rule.mode,"buyback");
  assert.equal(attempt.rule.triggerUnits,5200);
});
test("autoBuybackArm: guard/lower/partial/zero never auto-arm; peak96 caps 90, stop arms",()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async()=>({});
  const base={receipt:{filled:"3.00"},rule:{side:"YES"},peakUnits:7200,qtyUnits:300,
    chop:{firstBuyAtMs:close-800000,crossings:3,above40:true,chopActive:true}};
  const mk=r=>autoBuybackArm({claim,record:r,cycle:1,bounces:0,anchorCents:5000,
    wagerCents:100,percent:2,kalshi});
  assert.equal(mk({...base,reason:"DEADZONE_GUARD_SELL_40"}),null);
  assert.equal(mk({...base,reason:"DEADZONE_LOWER_SELL_35"}),null);
  assert.equal(mk({...base,reason:"CHOP_TRAIL_SELL",receipt:{filled:"1.00"}}),null); // partial
  assert.equal(mk({...base,reason:"CHOP_TRAIL_SELL",receipt:{filled:"0.00"}}),null);
  assert.equal(mk({...base,reason:"CHOP_TRAIL_SELL",peakUnits:9600}).levelUnits,9000); // cap, not cancel
  assert.equal(mk({...base,reason:"CHOP_TRAIL_SELL",peakUnits:8500}).levelUnits,8700);
  assert.equal(mk({...base,reason:"DEADZONE_STOP_SELL",peakUnits:4100}).levelUnits,4300); // stop: peak+2
  assert.equal(mk({...base,reason:"DEADZONE_STOP_SELL",receipt:{filled:"1.00"}}),null); // partial stop
});

test("no buy cap: cycle 6+ arms and buybacks",()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  assert.ok(arm({cycle:20}).a);
  const record={reason:"CHOP_TRAIL_SELL",receipt:{filled:"1.00"},rule:{side:"YES"},peakUnits:7200,qtyUnits:100};
  assert.equal(autoBuybackArm({claim,record,cycle:20,bounces:0,anchorCents:5000,wagerCents:100,percent:2,kalshi:async()=>({})}).cycle,21);
});

test("other-market cached position does not block this cross (live 2026-12-21)",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit}});
  a.cache={positions:[{ticker:"KXBTC15M-OTHER"}],funds:{equityCents:5000,cashCents:5000,exchangeCashCents:5000}};
  a.cacheAt=Date.now();
  a.observe(q(6100,6200));
  const attempt=a.observe(q(6000,6100));
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  a.stop();
});
test("new buy arm supersedes old arm for same market (double-buy guard)",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a:old}=arm({seed:{side:"NO",hitPrior,hit}});old.start();
  const{a:fresh}=arm({seed:{side:"NO",hitPrior,hit}});fresh.start();
  assert.equal(old.disarmed,true);
  old.observe(q(6100,6200));
  assert.equal(old.observe(q(6000,6100)),null); // superseded: never fires
  fresh.observe(q(6100,6200));
  const attempt=fresh.observe(q(6000,6100));
  assert.ok(attempt);
  const record=await fresh.submit(attempt);
  assert.equal(record.receipt.filled,"2.00");
  old.stop();fresh.stop();
});

test("autoBuybackArm after stop sell: peak41 stop30 fall25 cross up 43 buys",async()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async(m,p,b)=>({order:{order_id:"b1",client_order_id:b.client_order_id,fill_count:"2.00",remaining_count:"0.00"}});
  // Live 2026-12-21 14:15 shape: bought 40, peak ask 41, stop-sold ask 30.
  const record={reason:"DEADZONE_STOP_SELL",receipt:{filled:"2.00"},rule:{side:"YES"},
    peakUnits:4100,qtyUnits:200,
    chop:{firstBuyAtMs:close-800000,crossings:0,above40:false,chopActive:false}};
  const bb=autoBuybackArm({claim,record,cycle:1,bounces:0,anchorCents:5000,
    wagerCents:100,percent:2,kalshi,prevSample:q(2900,3000)});
  assert.ok(bb);assert.equal(bb.levelUnits,4300);assert.equal(bb.cycle,2);
  assert.equal(bb.observe(q(2400,2500)),null); // falls to 25: no buy
  assert.equal(bb.observe(q(3900,4000)),null); // 40 < 43: no buy
  assert.equal(bb.observe(q(4100,4200)),null); // 42 < 43: no buy
  const attempt=bb.observe(q(4200,4300)); // cross UP peak+2 43
  assert.ok(attempt);assert.equal(attempt.rule.mode,"buyback");
  assert.equal(attempt.rule.triggerUnits,4300);
  const rec=await bb.submit(attempt);
  assert.equal(rec.limitUnits,9900);assert.equal(rec.receipt.filled,"2.00");
  assert.equal(bb.observe(q(3900,4000)),null); // one attempt, no double-buy
});
test("stop buyback: falling through level / sitting below never buys",()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async()=>({order:{order_id:"b",fill_count:"1.00",remaining_count:"0.00"}});
  const record={reason:"DEADZONE_STOP_SELL",receipt:{filled:"1.00"},rule:{side:"YES"},
    peakUnits:4100,qtyUnits:100,
    chop:{firstBuyAtMs:close-800000,crossings:0,above40:false,chopActive:false}};
  const bb=autoBuybackArm({claim,record,cycle:1,bounces:0,anchorCents:5000,
    wagerCents:100,percent:2,kalshi,prevSample:q(4400,4500)});
  assert.equal(bb.observe(q(4100,4200)),null); // falling 45->42, below level 43: no buy
  assert.equal(bb.observe(q(3900,4000)),null); // keeps falling: no buy
  assert.equal(bb.observe(q(2400,2500)),null);
  assert.equal(bb.observe(q(4100,4200)),null); // back to 42, still below: no buy
  assert.ok(bb.observe(q(4200,4300))); // cross up through 43: buy
});
test("stop buyback: buys in last 2 minutes",()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async()=>({order:{order_id:"b",fill_count:"1.00",remaining_count:"0.00"}});
  const record={reason:"DEADZONE_STOP_SELL",receipt:{filled:"1.00"},rule:{side:"YES"},
    peakUnits:4100,qtyUnits:100,
    chop:{firstBuyAtMs:close-800000,crossings:0,above40:false,chopActive:false}};
  const bb=autoBuybackArm({claim,record,cycle:1,bounces:0,anchorCents:5000,
    wagerCents:100,percent:2,kalshi,prevSample:q(2900,3000,close-130000)});
  assert.equal(bb.observe(q(4100,4200,close-125000)),null);
  assert.ok(bb.observe(q(4200,4300,close-60000))); // cross up 43 in last 2min: buys
});
test("second stop sell re-arms buyback from its own peak",()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async()=>({order:{order_id:"b",fill_count:"1.00",remaining_count:"0.00"}});
  const chop={firstBuyAtMs:close-800000,crossings:0,above40:false,chopActive:false};
  // Buyback filled, peaked 40, stop-sold: new level = peak+2 42.
  const bb=autoBuybackArm({claim,cycle:2,bounces:0,anchorCents:5000,wagerCents:100,
    percent:2,kalshi,prevSample:q(2800,2900),
    record:{reason:"DEADZONE_STOP_SELL",receipt:{filled:"1.00"},rule:{side:"YES"},
      peakUnits:4000,qtyUnits:100,chop}});
  assert.ok(bb);assert.equal(bb.levelUnits,4200);assert.equal(bb.cycle,3);
  assert.equal(bb.observe(q(4000,4100)),null);
  assert.ok(bb.observe(q(4100,4200))); // cross up peak+2 42
});
test("phone-seeded buyback arm accepts low stop level 43 and cap 90, rejects >90",()=>{
  const{a}=arm({mode:"buyback",seed:{side:"YES",levelUnits:4300},cycle:2});
  assert.equal(a.observe(q(2400,2500)),null);
  assert.ok(a.observe(q(4200,4300)));a.stop();
  assert.ok(arm({mode:"buyback",seed:{side:"YES",levelUnits:9000},cycle:2}).a);
  assert.throws(()=>arm({mode:"buyback",seed:{side:"YES",levelUnits:9100},cycle:2}),/FAST_ARM_SEED/);
});

test("peak96 sell84 buyback90: falling to 90 no buy, cross up 90 buys",async()=>{
  const {autoBuybackArm}=require("../lib/kalshi-deadzone-fast");
  const kalshi=async(m,p,b)=>({order:{order_id:"b9",client_order_id:b.client_order_id,fill_count:"1.00",remaining_count:"0.00"}});
  const record={reason:"CHOP_TRAIL_SELL",receipt:{filled:"1.00"},rule:{side:"YES"},
    peakUnits:9600,qtyUnits:100,
    chop:{firstBuyAtMs:close-800000,crossings:0,above40:true,chopActive:false}};
  // Arm seeded while ask still 96: falling down to 90 must NOT buy.
  const bb=autoBuybackArm({claim,record,cycle:2,bounces:0,anchorCents:5000,
    wagerCents:200,percent:2,kalshi,prevSample:q(9500,9600)});
  assert.equal(bb.levelUnits,9000);
  assert.equal(bb.observe(q(8900,9000)),null); // falling to 90: no buy
  assert.equal(bb.observe(q(8800,8900)),null); // below: no buy
  const attempt=bb.observe(q(8900,9000)); // cross UP through 90: buy
  assert.ok(attempt);assert.equal(attempt.rule.triggerUnits,9000);
  const rec=await bb.submit(attempt);
  assert.equal(rec.limitUnits,9900);
});
test("buyback trigger87 ask95 fills wherever (no limit)",async()=>{
  const{a}=arm({mode:"buyback",seed:{side:"YES",levelUnits:8700},cycle:2,wagerCents:200});
  assert.equal(a.observe(q(8500,8600)),null);
  const attempt=a.observe(q(9400,9500));
  assert.ok(attempt);
  const rec=await a.submit(attempt);
  assert.equal(rec.limitUnits,9900);assert.equal(rec.fillUnits,9500);a.stop();
});
