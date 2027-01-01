"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
process.env.PASSWORD="test-password";
process.env.KALSHI_DAILY_BTC_ENABLED="true";
process.env.KALSHI_PATTERN_LIVE_ENABLED="true";
const handler=require("../api/kalshi");
const dz=require("../lib/kalshi-deadzone");
async function call(body,token){
  let status=null,payload=null;
  const req={method:"POST",query:{},body,headers:token?{authorization:"Bearer "+token}:{}};
  const res={setHeader(){},status(c){status=c;return this;},json(p){payload=p;return this;}};
  await handler(req,res);
  return{status,payload};
}
test("capabilities advertise leave-10 version (old phone START stands down)",async()=>{
  const r=await call({action:"capabilities"});
  assert.equal(r.status,200);
  assert.equal(r.payload.patternScheduleVersion,dz.VERSION);
  assert.equal(r.payload.patternManagedCycleVersion,dz.VERSION);
  assert.equal(r.payload.patternScheduleVersion,"btc-leave10-filtered-sell7ema-24h-v24");
  assert.notEqual(r.payload.patternScheduleVersion,
    "btc-slowbulk-minutes-hours-nopurple-v15");
});
test("old-version pattern_buy refused definite, no order path",async()=>{
  const s=await call({action:"start_session",password:"test-password"});
  assert.equal(s.status,200);
  const token=s.payload.sessionToken;
  // Slow-bulk shape: ruleId 95 (kept), old strategyVersion, mark 3975.
  const old=await call({action:"pattern_buy",ruleId:95,markUnits:3975,cycle:1,percent:2,
    strategyVersion:"btc-slowbulk-minutes-hours-nopurple-v15"},token);
  assert.equal(old.status,409);assert.equal(old.payload.error,"PATTERN_NOT_MATCHED_RULE");
  // New rule id but missing version also refused.
  const noVer=await call({action:"pattern_buy",ruleId:dz.RULE_ID,markUnits:1430,cycle:1,percent:5},token);
  assert.equal(noVer.status,409);
  // STOP disarm accepted for the session.
  const stop=await call({action:"pattern_disarm"},token);
  assert.equal(stop.status,200);assert.equal(stop.payload.ok,true);
});

