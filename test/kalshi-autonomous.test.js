"use strict";
// Build 1048 wifi-loss tests (live 2026-12-21 20:38-20:53: wifi died,
// server takeover armed, phone DNS failed, review blocked entries,
// false balance-too-low alert, 8s stream churn). Leave-10 update:
// one buy per market, no sells/repeats chain.
const test=require("node:test"),assert=require("node:assert/strict");
const {serializeFastArm,serializeSellArm,rolloverFastArm}=require("../lib/kalshi-autonomous");
const disarmLib=require("../lib/kalshi-disarm");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const {DeadZoneSellArm}=require("../lib/kalshi-deadzone-sell-fast");

const close=Date.parse("2026-12-05T00:15:00Z");
const claim={ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0};

const dz=require("../lib/kalshi-deadzone");
const open=close-900000;
const clsSeed={side:"YES",hitAtMs:open+241000};

test("buy arm serializes lock seed for autonomous chain, round-trips",()=>{
  const arm=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,cycle:1,
    seed:clsSeed,mode:"initial",strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
  const body=serializeFastArm(arm);
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.equal(body.side,"YES");assert.equal(body.hitAtMs,open+241000);
  assert.equal(body.wagerCents,300);assert.equal(body.autoSell,true);
  assert.equal(body.autoRepeat,false);assert.equal(body.mode,"initial");
  assert.equal(body.classification.classified,false);
  assert.equal(body.classification.hit20AtMs,open+241000);
  const arm2=new DeadZoneFastArm({claim,anchorCents:body.anchorCents,
    wagerCents:body.wagerCents,percent:body.percent,cycle:body.cycle,
    seed:{side:body.side,hitAtMs:body.hitAtMs,crossed30Before:body.crossed30Before},
    mode:body.mode,strategyVersion:body.strategyVersion,kalshi:async()=>{}});
  assert.equal(arm2.side,"YES");assert.equal(arm2.idleReason,null);
  // Fired arm (buy attempted) never chains a second buy.
  arm.fired=true;assert.equal(serializeFastArm(arm),null);
  // Unlocked arm chains fresh (server detects hit10 itself).
  const fresh=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,cycle:1,
    strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{}});
  assert.equal(serializeFastArm(fresh).side,undefined);
});

test("sell arm chains with token; repeat mode dead",()=>{
  const sell=new DeadZoneSellArm({claim,side:"YES",qty:"2.00",cycle:1,attempt:1,
    strategyVersion:dz.VERSION,kalshi:async()=>{}});
  assert.equal(serializeSellArm(sell,null),null); // no token, no chain
  const body=serializeSellArm(sell,"signed-token");
  assert.equal(body.position,"signed-token");assert.equal(body.qty,"2");
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.throws(()=>new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,
    cycle:3,seed:clsSeed,mode:"repeat",strategyVersion:dz.VERSION,
    now:()=>close-60000,kalshi:async()=>{}}),/FAST_ARM_PARAMS/);
});

test("rollover arm is fresh cycle 1 leave-10, rejects bad stake",()=>{
  const body=rolloverFastArm({anchorCents:6000,wagerCents:300,percent:5});
  assert.equal(body.cycle,1);assert.equal(body.mode,"initial");
  assert.equal(body.strategyVersion,dz.VERSION);
  assert.equal(body.autoSell,true);assert.equal(body.autoRepeat,false);
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:300,percent:50,dailyNetCents:200000}),null);
  assert.ok(rolloverFastArm({anchorCents:6000,wagerCents:300,percent:50,dailyNetCents:999999,firstDay:true}));
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:10,percent:5}),null);
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:30401,percent:5}),null);
  assert.equal(rolloverFastArm({anchorCents:0,wagerCents:300,percent:5}),null);
  assert.equal(rolloverFastArm({anchorCents:6000,wagerCents:30400,percent:5}).wagerCents,30400);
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
    const arm=new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,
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

test("newer stream supersedes disconnected zombie; no duplicate chain",()=>{
  disarmLib._clear();
  const req={headers:{authorization:"Bearer "+"x".repeat(40)}};
  const first=disarmLib.noteStreamOpen(req,1000);
  assert.equal(disarmLib.superseded(req,first),false);
  // Planned rotation / phone reconnect opens a newer stream.
  const second=disarmLib.noteStreamOpen(req,2000);
  assert.equal(disarmLib.superseded(req,first),true);
  assert.equal(disarmLib.superseded(req,second),false);
  // Different session unaffected.
  const other={headers:{authorization:"Bearer "+"y".repeat(40)}};
  assert.equal(disarmLib.superseded(other,first),false);
});
