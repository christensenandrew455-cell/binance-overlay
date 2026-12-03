"use strict";
const test=require("node:test"),a=require("node:assert/strict");
const {planMinuteRead,startReason,observationReason}=require("../lib/kalshi-pattern-sample-timing");
const t=Date.parse("2026-12-03T15:01:00Z");
test("advance request waits for real minute; accepts only on-time observations",()=>{
 a.deepEqual(planMinuteRead(t,t-6000),{ok:true,waitMs:6000});
 a.deepEqual(planMinuteRead(t,t+1000),{ok:true,waitMs:0});
 a.equal(startReason(t,t-1),"STARTED_EARLY");
 a.equal(observationReason(t,t,t+2000),null);
 a.equal(observationReason(t,t,t+2001),"LATE_RESPONSE");
 a.equal(observationReason(t,t+1500,t+2001),"LATE_RESPONSE");
 a.equal(observationReason(t,t+2001,t+2100),"STARTED_LATE");
});
test("unreasonable, stale and unaligned targets rejected; legacy callers unchanged",()=>{
 for(const bad of [t+1,t-60000,t+60000,null,""+t])a.equal(planMinuteRead(bad,t).ok,false);
 a.equal(planMinuteRead(t,t-8001).ok,false);
 a.equal(planMinuteRead(t,t+2001).ok,false);
 a.deepEqual(planMinuteRead(undefined,t),{ok:true,waitMs:0});
 a.equal(observationReason(undefined,t,t+2000),null);
 a.equal(observationReason(undefined,t,t+2001),"LATE_RESPONSE");
 a.equal(observationReason(t,t,t-1),"INVALID_CLOCK");
});
