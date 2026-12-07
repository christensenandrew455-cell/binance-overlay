"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {signal,dailyBudget,exitState,easternParts}=require("../lib/btc-aggressive-daily-policy");
const q={ticker:"KXBTC15M-EXAMPLE",closeTime:"2026-12-07T13:15:00Z",observedAt:Date.parse("2026-12-07T13:09:00Z"),yesAsk:5500};
test("BTC YES checkpoint, inclusive price band and Eastern hours",()=>{
  assert.equal(signal(q),true);
  assert.equal(signal({...q,yesAsk:7400}),true);
  for(const changes of [{yesAsk:5499},{yesAsk:7401},{ticker:"KXETH15M-EXAMPLE"},{observedAt:q.observedAt-1},{observedAt:q.observedAt+2001},{closeTime:"2026-12-07T12:15:00Z",observedAt:q.observedAt-3600000},{closeTime:"2026-12-08T01:15:00Z",observedAt:q.observedAt+12*3600000}]) assert.equal(signal({...q,...changes}),false);
});
test("day boundaries account for Eastern daylight saving time",()=>{
  assert.deepEqual(easternParts(Date.parse("2026-07-01T03:59:59Z")),{day:"2026-06-30",hour:23});
  assert.deepEqual(easternParts(Date.parse("2026-12-07T05:00:00Z")),{day:"2026-12-07",hour:0});
});
test("30 percent remains fixed within a day and recomputes from next opening equity",()=>{
  const funds={dayOpeningEquityCents:8000,cashCents:10000,equityCents:10000,initialEquityCents:8000};
  assert.deepEqual(dailyBudget(funds),{locked:false,targetCents:2400,availableCents:2400});
  assert.equal(dailyBudget({...funds,dayOpeningEquityCents:10000}).targetCents,3000);
  assert.equal(dailyBudget({...funds,cashCents:1000}).availableCents,1000);
  assert.equal(dailyBudget({...funds,cashCents:4000,equityCents:4000}).locked,true);
});
test("wide stops and 20 cent activation use actual bid and recorded peak",()=>{
  assert.equal(exitState({entry:7400,peak:7400,bid:900}).reason,"stop_loss");
  assert.equal(exitState({entry:6000,peak:7900,bid:1000}).reason,null);
  assert.equal(exitState({entry:6000,peak:8000,bid:1500}).reason,"trailing_stop");
  assert.equal(exitState({entry:6000,peak:6000,bid:8500}).peak,8500);
  assert.equal(exitState({entry:7400,peak:9500,bid:0}).reason,null);
});
