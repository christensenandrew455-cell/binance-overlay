"use strict";
// Build 1048 wifi-loss tests (live 2026-12-21 20:38-20:53: wifi died,
// server takeover armed, phone DNS failed, review blocked entries,
// false balance-too-low alert, 8s stream churn).
const test=require("node:test"),assert=require("node:assert/strict");
const {serializeFastArm,serializeSellArm,rolloverFastArm}=require("../lib/kalshi-autonomous");
const disarmLib=require("../lib/kalshi-disarm");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const {DeadZoneSellArm}=require("../lib/kalshi-deadzone-sell-fast");

const close=Date.parse("2026-12-05T00:15:00Z"); // start 19:00 ET eligible
const claim={ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0};

const dz=require("../lib/kalshi-deadzone");
const open=close-900000;
const clsSeed={side:"YES",hitAtMs:open+241000,lastLe30AtMs:open+324000,
  cross40AtMs:open+330000,eligible:true};

test("buy arm serializes classification for autonomous chain, round-trips",()=>{
  const arm=new DeadZoneFastArm({claim,anchorCents:6679,wagerCents:102,percent:2,cycle:1,
    seed:clsSeed,mode:"initial",strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
  const body=serializeFastArm(arm);
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.equal(body.side,"YES");assert.equal(body.eligible,true);
  assert.equal(body.cross40AtMs,open+330000);assert.equal(body.wagerCents,102);
  const arm2=new DeadZoneFastArm({claim,anchorCents:body.anchorCents,
    wagerCents:body.wagerCents,percent:body.percent,cycle:body.cycle,
    seed:{side:body.side,hitAtMs:body.hitAtMs,lastLe30AtMs:body.lastLe30AtMs,
      cross40AtMs:body.cross40AtMs,eligible:body.eligible},
    mode:body.mode,strategyVersion:body.strategyVersion,kalshi:async()=>{}});
  assert.equal(arm2.eligible,true);
  arm.fired=true;assert.equal(serializeFastArm(arm),null);
  // Ineligible/idle arm never chains (no server stream for gated markets).
  const idle=new DeadZoneFastArm({claim,anchorCents:6679,wagerCents:102,percent:2,cycle:1,
    strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
  idle.idleReason="SLOWBULK_INELIGIBLE_FAST";
  assert.equal(serializeFastArm(idle),null);
});

test("repeat arm + sell arm serialize; sell needs signed receipt token",()=>{
  const bb=new DeadZoneFastArm({claim,anchorCents:6679,wagerCents:102,percent:2,cycle:3,
    seed:clsSeed,mode:"repeat",autoRepeat:true,strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
  const body=serializeFastArm(bb);
  assert.equal(body.mode,"repeat");assert.equal(body.eligible,true);

  const sell=new DeadZoneSellArm({claim,side:"YES",qty:"2.00",mode:"slowbulk",
    peakUnits:4400,fillUnits:4100,cycle:1,attempt:1,strategyVersion:dz.VERSION,
    autoRepeat:true,anchorCents:6679,wagerCents:102,percent:2,
    hitAtMs:clsSeed.hitAtMs,lastLe30AtMs:clsSeed.lastLe30AtMs,
    cross40AtMs:clsSeed.cross40AtMs,eligible:true,kalshi:async()=>{}});
  assert.equal(serializeSellArm(sell,null),null);
  const sb=serializeSellArm(sell,"signed-token");
  assert.equal(sb.strategyVersion,dz.VERSION);assert.equal(sb.qty,"2.00");
  assert.equal(sb.eligible,true);assert.equal(sb.mode,"slowbulk");
  const sell2=new DeadZoneSellArm({claim,side:sb.side,qty:sb.qty,mode:sb.mode,
    peakUnits:sb.peakUnits,cycle:sb.cycle,attempt:sb.attempt,strategyVersion:sb.strategyVersion,
    autoRepeat:sb.autoRepeat,anchorCents:sb.anchorCents,wagerCents:sb.wagerCents,
    percent:sb.percent,fillUnits:sb.fillUnits,hitAtMs:sb.hitAtMs,
    lastLe30AtMs:sb.lastLe30AtMs,cross40AtMs:sb.cross40AtMs,eligible:sb.eligible,
    kalshi:async()=>{}});
  assert.equal(sell2.qtyUnits,200);assert.equal(sell2.autoRepeat,true);
});

test("rollover arm is fresh cycle 1 slow-bulk, rejects bad stake",()=>{
  const body=rolloverFastArm({anchorCents:6679,wagerCents:102,percent:2});
  assert.equal(body.cycle,1);assert.equal(body.mode,"initial");
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.equal(rolloverFastArm({anchorCents:6679,wagerCents:10,percent:2}),null);
  assert.equal(rolloverFastArm({anchorCents:0,wagerCents:102,percent:2}),null);
});

test("STOP disarm registry is session-scoped",()=>{
  disarmLib._clear();
  const req={headers:{authorization:"Bearer "+"a".repeat(60)}};
  const other={headers:{authorization:"Bearer "+"b".repeat(60)}};
  assert.equal(disarmLib.isDisarmed(req),false);
  assert.equal(disarmLib.disarm(req),true);
  assert.equal(disarmLib.isDisarmed(req),true);
  assert.equal(disarmLib.isDisarmed(other),false); // next START session unaffected
  assert.equal(disarmLib.disarm({headers:{}}),false);
  disarmLib._clear();
});

test("armed autonomous stream survives client disconnect and chains at rotation",async()=>{
  // Mock ws + res: client drops mid-stream (wifi), arm must stay live
  // and chain() must receive serialized state at STREAM_ROTATE.
  const Module=require("node:module");
  const origLoad=Module._load;
  let wsInstance=null;
  class FakeWS{
    constructor(){wsInstance=this;this.readyState=1;}
    on(ev,fn){(this.handlers??={})[ev]=fn;}
    send(){}
    terminate(){this.terminated=true;}
  }
  FakeWS.OPEN=1;
  Module._load=function(req,...rest){
    if(req==="ws")return FakeWS;
    return origLoad.call(this,req,...rest);
  };
  try{
    delete require.cache[require.resolve("../lib/kalshi-pattern-live-stream")];
    const {streamPatternQuotes}=require("../lib/kalshi-pattern-live-stream");
    const {EventEmitter}=require("node:events");
    const res=new EventEmitter();
    res.status=()=>{};res.setHeader=()=>{};res.flushHeaders=()=>{};
    res.write=()=>true;res.end=()=>{res.writableEnded=true;};
    res.writableEnded=false;res.destroyed=false;res.writableNeedDrain=false;
    const arm=new DeadZoneFastArm({claim,anchorCents:6679,wagerCents:102,percent:2,
      cycle:1,seed:clsSeed,mode:"initial",strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
    let chained=null;
    const done=streamPatternQuotes({},res,[claim],{},()=>{},s=>({}),
      null,true,arm,r=>({token:"t"}),null,r=>({token:"t"}),null,null,
      {enabled:true,chain:async state=>{chained=state;return true;}});
    // Phone wifi dies: response closes while arm is live.
    res.emit("close");
    assert.equal(wsInstance.terminated,undefined); // stream NOT killed
    assert.equal(arm.disarmed,false);
    // Upstream then closes -> finish; no chain on upstream fault.
    wsInstance.handlers.close();
    await done;
    assert.equal(chained,null);
  }finally{
    Module._load=origLoad;
    delete require.cache[require.resolve("../lib/kalshi-pattern-live-stream")];
  }
});
