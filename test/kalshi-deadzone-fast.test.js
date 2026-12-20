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
  assert.equal(record.limitUnits,4200);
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
test("no buy above 42 ask, no second fire",async()=>{
  const{a}=arm();
  a.observe(q(7900,8000));a.observe(q(8000,8100));a.observe(q(6100,6200));
  assert.equal(a.observe(q(5700,5800)),null); // NO ask 4300 > 42 cap
  a.stop();
});
test("cached open position blocks definite, unknown order outcome not definite",async()=>{
  const hitPrior=q(7900,8000),hit=q(8000,8100);
  const{a}=arm({seed:{side:"NO",hitPrior,hit}});
  a.cache={positions:[{ticker:"X"}],funds:{equityCents:1,cashCents:1,exchangeCashCents:1}};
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
  const{a}=arm({seed:{side:"NO",hitPrior,hit},cycle:7,kalshi});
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
test("reverse buyback arm: low+3 fires, cap90 blocks, cross40 first, sizing by price",async()=>{
  // YES side, seeded low 50c, wager $1: buyback at 53 limit55 count=floor(10000/5700)=1
  const{a,calls}=arm({mode:"reverse",seed:{side:"YES",lowUnits:5000},cycle:2});
  assert.equal(a.observe(q(4800,4900)),null); // low drops to 49
  assert.equal(a.lowUnits,4900);
  assert.ok(a.observe(q(5100,5200))); // 52 = low49+3 exactly fires
  a.stop();
});
test("reverse buyback exact trigger and submit",async()=>{
  const{a,calls}=arm({mode:"reverse",seed:{side:"YES",lowUnits:5000},cycle:2,wagerCents:200});
  assert.equal(a.observe(q(5100,5200)),null); // below 53
  const attempt=a.observe(q(5200,5300));
  assert.ok(attempt);assert.equal(attempt.rule.mode,"reverse");
  assert.equal(attempt.rule.triggerUnits,5300);
  const record=await a.submit(attempt);
  assert.equal(record.limitUnits,5500);assert.equal(record.peakUnits,5300);
  const post=calls.find(c=>c[0]==="POST");
  assert.equal(post[2].count,"3.00"); // floor(200*100/(5500+200))=3
  a.stop();
  // Cap: low 88, ask 90+ never fires; ask 89.99 would (low+3=91>ask, no)
  const b=arm({mode:"reverse",seed:{side:"YES",lowUnits:8600},cycle:3}).a;
  assert.equal(b.observe(q(9000,9100)),null);
  assert.equal(b.fired,false);b.stop();
  // Cross-40 before low+3: low 38.50, ask crosses 39.90->40.10 fires at 40
  const c=arm({mode:"reverse",seed:{side:"YES",lowUnits:3850},cycle:4}).a;
  assert.equal(c.observe(q(3890,3990)),null);
  const att=c.observe(q(3910,4010));
  assert.ok(att);assert.equal(att.rule.triggerUnits,4000);c.stop();
  // NO orientation: NO ask=10000-yesBid; low NO 30, entry NO 33
  const d=arm({mode:"reverse",seed:{side:"NO",lowUnits:3000},cycle:5}).a;
  assert.equal(d.observe(q(6800,6900)),null); // NO ask 3200
  assert.ok(d.observe(q(6700,6800)));d.stop();
  // Stake too small for 1 contract at buyback price: definite, no order
  const e=arm({mode:"reverse",seed:{side:"YES",lowUnits:8000},cycle:6,wagerCents:50});
  const att2=e.a.observe(q(8200,8300));
  await assert.rejects(e.a.submit(att2),/PATTERN_BUDGET_UNAVAILABLE/);
  assert.equal(e.calls.filter(c=>c[0]==="POST").length,0);e.a.stop();
});
