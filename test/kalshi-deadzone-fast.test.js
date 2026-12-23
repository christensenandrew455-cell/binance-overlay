"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm,autoRepeatArm}=require("../lib/kalshi-deadzone-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.now()+600000,closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime};
const open=close-900000;
let seq=0;
// YES ask sample at second sec into market.
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,streamId:"s",streamSeq:++seq,yesBid:ask-100,yesAsk:ask});
// NO ask sample: yesBid=10000-noAsk.
const nq=(noAsk,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,streamId:"s",streamSeq:++seq,yesBid:10000-noAsk,yesAsk:10100-noAsk});
function arm(extra={}){
  const calls=[];
  const a=new DeadZoneFastArm({claim,anchorCents:5000,wagerCents:200,percent:2,cycle:1,
    strategyVersion:dz.VERSION,
    kalshi:async(method,path,body)=>{calls.push([method,path,body]);
      if(path.startsWith("/portfolio/positions"))return{market_positions:[]};
      return{order:{order_id:"o1",client_order_id:body.client_order_id,fill_count:"2.00",remaining_count:"0.00"}};},
    readFunds:async()=>({equityCents:5000,cashCents:5000,exchangeCashCents:5000}),...extra});
  return{a,calls};
}
// Drive hit20 (sec240) -> last<=30 sec250 -> slow cross40 sec256 (dt6s).
function driveSlow(a){
  assert.equal(a.observe(q(2100,240)),null);
  assert.equal(a.observe(q(2000,241)),null); // hit20 locks YES
  assert.equal(a.side,"YES");
  assert.equal(a.observe(q(3000,250)),null); // last <=30
  assert.equal(a.observe(q(3500,253)),null);
  assert.equal(a.observe(q(4000,256)),null); // cross40, blue line ~5390: no buy yet
  assert.equal(a.eligible,true);assert.equal(a.dt30Ms,6000);
}

test("slow eligible: blue cross buys no-limit, sizing from line+2",async()=>{
  const{a,calls}=arm();driveSlow(a);
  // sec540 blue 3975: prior below, cross up gap to 68 fills wherever.
  assert.equal(a.observe(q(3900,539)),null);
  const attempt=a.observe(q(6800,540));
  assert.ok(attempt);assert.equal(attempt.rule.triggerUnits,3975);
  assert.equal(attempt.rule.mode,"initial");
  const record=await a.submit(attempt);
  assert.equal(record.limitUnits,9900);assert.equal(record.fillUnits,6800);
  assert.equal(record.eligible,true);
  const post=calls.find(c=>c[0]==="POST");
  assert.equal(post[2].price,"0.9900"); // no limit
  assert.equal(post[2].count,"4.00"); // floor(20000/(3975+200))=4
  assert.equal(a.observe(q(6900,541)),null); // one attempt per arm
  a.stop();
});

test("no buy before hit20, even above blue line",()=>{
  const{a}=arm();
  assert.equal(a.observe(q(6000,240)),null);
  assert.equal(a.observe(q(6100,300)),null); // above blue, never hit20
  assert.equal(a.side,null);assert.equal(a.fired,false);
  a.stop();
});

test("fast dt30<=5s incl exactly5 and jump 28->41: never buys",()=>{
  for(const [lastSec,crossSec,lastAsk,crossAsk] of [[250,255,3000,4000],[250,254,3000,4000],[250,251,2800,4100]]){
    const{a}=arm();
    a.observe(q(2100,240));a.observe(q(2000,241));
    a.observe(q(lastAsk,lastSec));
    assert.equal(a.observe(q(crossAsk,crossSec)),null);
    assert.equal(a.eligible,false);assert.equal(a.idleReason,"SLOWBULK_INELIGIBLE_FAST");
    assert.equal(a.observe(q(9000,600)),null); // never buys later either
    a.stop();
  }
});

test("dt30 reset: fall back <=30 resets last-<=30 time",()=>{
  const{a}=arm();
  a.observe(q(2100,240));a.observe(q(2000,241));
  a.observe(q(3000,250));a.observe(q(3900,258)); // rising, not yet 40
  a.observe(q(2900,260)); // falls <=30: reset
  assert.equal(a.observe(q(4000,264)),null); // dt30=4s from reset: fast
  assert.equal(a.idleReason,"SLOWBULK_INELIGIBLE_FAST");
  a.stop();
  const b=arm().a;
  b.observe(q(2100,240));b.observe(q(2000,241));
  b.observe(q(3000,250));b.observe(q(3900,258));b.observe(q(2900,260));
  assert.equal(b.observe(q(4000,266)),null); // dt30=6s from reset: slow
  assert.equal(b.eligible,true);b.stop();
});

test("rare minutes at cross40 never buy; eligible 12.9min and 1.0min",()=>{
  // cross40 sec60 = 14min left rare; sec120=13min rare; sec840=1min eligible
  for(const crossSec of [60,119,120,841,870]){
    const{a}=arm();
    const hitSec=Math.max(1,crossSec-20);
    a.observe(q(2100,hitSec));a.observe(q(2000,hitSec+1));
    a.observe(q(3000,crossSec-6));
    assert.equal(a.observe(q(4000,crossSec)),null);
    assert.equal(a.idleReason,"SLOWBULK_INELIGIBLE_RARE_MINUTE",String(crossSec));
    assert.equal(a.observe(q(9000,Math.min(899,crossSec+10))),null);
    a.stop();
  }
  // 12.9 min left: cross at sec126 (774s left=12.9min)
  const{a}=arm();
  a.observe(q(2100,100));a.observe(q(2000,101));a.observe(q(3000,120));
  assert.equal(a.observe(q(4000,126)),null);assert.equal(a.eligible,true);a.stop();
  // Exactly 1.0 min left: cross sec840, purple line 9000, ask40<90 no buy yet but eligible
  const b=arm().a;
  b.observe(q(2100,800));b.observe(q(2000,801));b.observe(q(3000,834));
  assert.equal(b.observe(q(4000,840)),null);assert.equal(b.eligible,true);
  assert.equal(b.observe(q(8900,841)),null); // below purple 90
  assert.ok(b.observe(q(9000,842))); // cross up purple cap90 buys
  b.stop();
});

test("already above blue at classification buys immediately",()=>{
  const{a}=arm();
  a.observe(q(2100,500));a.observe(q(2000,501));a.observe(q(3000,510));
  // cross40 sec516 jumps to 50, blue line sec516 ~41: immediate buy
  const attempt=a.observe(q(5000,516));
  assert.ok(attempt);assert.equal(attempt.levelSeed,true);
  assert.equal(attempt.rule.triggerUnits,dz.buyLineUnits(516));
  a.stop();
});

test("seeded eligible arm level-fires above blue; ineligible seed rejected",()=>{
  const seed={side:"YES",hitAtMs:open+241000,lastLe30AtMs:open+250000,
    cross40AtMs:open+256000,eligible:true};
  const{a}=arm({seed,cycle:3});
  const attempt=a.observe(q(6000,540)); // already above blue 3975
  assert.ok(attempt&&attempt.levelSeed);a.stop();
  assert.throws(()=>arm({seed:{...seed,cross40AtMs:open+255000}}),/FAST_ARM_INELIGIBLE_FAST/);
  assert.throws(()=>arm({seed:{side:"YES",hitAtMs:open+241000,eligible:true}}),/FAST_ARM_SEED/);
  assert.throws(()=>arm({mode:"repeat"}),/FAST_ARM_SEED/);
});

test("old version / old buyback mode rejected definite (1052 stands down)",()=>{
  assert.throws(()=>arm({strategyVersion:undefined}),/FAST_ARM_VERSION/);
  assert.throws(()=>arm({strategyVersion:"btc-buy40-stop30-asktrail12-peakplus2cap90-nolimit-v13"}),/FAST_ARM_VERSION/);
  assert.throws(()=>arm({mode:"buyback"}),/FAST_ARM_PARAMS/);
});

test("NO side orientation slow eligible blue cross",async()=>{
  const{a,calls}=arm();
  a.observe(nq(2100,240));a.observe(nq(2000,241));assert.equal(a.side,"NO");
  a.observe(nq(3000,250));a.observe(nq(4000,256));assert.equal(a.eligible,true);
  assert.equal(a.observe(nq(3900,539)),null);
  const attempt=a.observe(nq(4100,540));assert.ok(attempt);
  const record=await a.submit(attempt);assert.equal(record.receipt.filled,"2.00");
  const post=calls.find(c=>c[0]==="POST");assert.equal(post[2].price,"0.0100");
  a.stop();
});

test("purple cap90: cross up 90 buys, falling to 90 does not",()=>{
  const seed={side:"YES",hitAtMs:open+241000,lastLe30AtMs:open+250000,
    cross40AtMs:open+256000,eligible:true};
  const{a}=arm({seed,mode:"repeat",cycle:5});
  assert.ok(a.observe(q(9500,850))); // seeded eligible, already above purple: immediate
  a.stop();
  const b=arm({seed,mode:"repeat",cycle:5}).a;
  b.seedPrev(q(9500,849));
  assert.equal(b.observe(q(9000,850)),null); // falling to 90: no cross up
  assert.equal(b.observe(q(8900,851)),null);
  const attempt=b.observe(q(9000,852)); // cross up through 90
  assert.ok(attempt);assert.equal(attempt.rule.triggerUnits,9000);
  b.stop();
});

test("unlimited repeats: autoRepeatArm after full sell, partial never",async()=>{
  const kalshi=async(m,p,b)=>({order:{order_id:"b1",client_order_id:b.client_order_id,fill_count:"2.00",remaining_count:"0.00"}});
  const record={reason:dz.SELL_REASON,receipt:{filled:"2.00"},rule:{side:"YES"},
    qtyUnits:200,eligible:true,hitAtMs:open+241000,lastLe30AtMs:open+250000,cross40AtMs:open+256000};
  for(const cycle of [1,5,20,99]){
    const bb=autoRepeatArm({claim,record,cycle,anchorCents:5000,wagerCents:200,
      percent:2,kalshi,prevSample:q(1500,539)});
    assert.ok(bb);assert.equal(bb.cycle,cycle+1);assert.equal(bb.mode,"repeat");
    assert.equal(bb.observe(q(3900,539)),null);
    assert.ok(bb.observe(q(4100,540)));bb.stop();
  }
  assert.equal(autoRepeatArm({claim,record:{...record,receipt:{filled:"1.00"}},cycle:1,
    anchorCents:5000,wagerCents:200,percent:2,kalshi}),null); // partial
  assert.equal(autoRepeatArm({claim,record:{...record,reason:"CHOP_TRAIL_SELL"},cycle:1,
    anchorCents:5000,wagerCents:200,percent:2,kalshi}),null); // old reason dead
  assert.equal(autoRepeatArm({claim,record:{...record,eligible:false},cycle:1,
    anchorCents:5000,wagerCents:200,percent:2,kalshi}),null);
});

test("stake too small for 1 contract at line: definite, no order; 160 cap",async()=>{
  const seed={side:"YES",hitAtMs:open+241000,lastLe30AtMs:open+250000,
    cross40AtMs:open+256000,eligible:true};
  const small=arm({seed,wagerCents:25});
  const att=small.a.observe(q(9000,840)); // purple 90, sizing 92c > 25c stake
  assert.ok(att);
  await assert.rejects(small.a.submit(att),e=>e.definite&&e.message==="PATTERN_BUDGET_UNAVAILABLE");
  assert.equal(small.calls.filter(c=>c[0]==="POST").length,0);small.a.stop();
  const big=arm({seed,wagerCents:14720});
  const att2=big.a.observe(q(4100,540));
  const rec=await big.a.submit(att2);
  const post=big.calls.find(c=>c[0]==="POST");
  assert.equal(post[2].count,"160.00"); // cap, never above
  big.a.stop();
});

test("cached open position blocks; superseded/STOP-disarmed never fires",async()=>{
  const seed={side:"YES",hitAtMs:open+241000,lastLe30AtMs:open+250000,
    cross40AtMs:open+256000,eligible:true};
  const{a}=arm({seed});
  a.cache={positions:[{ticker:claim.ticker}],funds:{equityCents:1,cashCents:1,exchangeCashCents:1}};
  a.cacheAt=Date.now();
  const att=a.observe(q(4100,540));
  await assert.rejects(a.submit(att),e=>e.definite&&e.message==="OPEN_POSITION_EXISTS");
  a.stop();
  const old=arm({seed}).a;old.start();
  const fresh=arm({seed}).a;fresh.start();
  assert.equal(old.disarmed,true);
  assert.equal(old.observe(q(4100,540)),null);
  await assert.rejects(old.submit({rule:{id:dz.RULE_ID},entry:q(4100,540)}),/FAST_ARM_SUPERSEDED/);
  fresh.disarm(); // STOP
  assert.equal(fresh.observe(q(4100,540)),null);
  old.stop();fresh.stop();
});

test("zero-fill corrected from fills; refresh 429 backoff",async()=>{
  const seed={side:"YES",hitAtMs:open+241000,lastLe30AtMs:open+250000,
    cross40AtMs:open+256000,eligible:true};
  const kalshi=async(method,path,body)=>{
    if(path.startsWith("/portfolio/positions"))return{market_positions:[]};
    if(method==="POST")return{order:{order_id:"o7",client_order_id:body.client_order_id,fill_count:"0.00",remaining_count:"0.00"}};
    if(path.startsWith("/portfolio/fills"))return{fills:[{fill_id:"f1",order_id:"o7",ticker:claim.ticker,exchange_index:0,
      book_side:"bid",count_fp:"1.00",yes_price_dollars:"0.4100",no_price_dollars:"0.5900",fee_cost:"0.016800"}],cursor:""};
    throw new Error("unexpected "+path);};
  const{a}=arm({seed,kalshi});
  const record=await a.submit(a.observe(q(4100,540)));
  assert.equal(record.receipt.filled,"1.00");assert.equal(record.receipt.zeroFillCorrected,true);
  a.stop();
  let reads=0;const b=arm({kalshi:async()=>{reads++;throw Object.assign(new Error("KALSHI_RATE_LIMITED"),{status:429});}}).a;
  await b.refresh();await b.refresh();assert.equal(reads,1);b.stop();
});
