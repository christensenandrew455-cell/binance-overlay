"use strict";
const assert=require("node:assert/strict");
const test=require("node:test");
const {validEntryWindow,ranges}=require("../lib/kalshi-range-schedule");
test("74 exact slots; 11:15 PM accepts 10–1 remaining only",()=>{
  assert.equal(ranges.filter(Boolean).length,74);
  const close="2026-11-30T04:30:00Z",t=Date.parse(close);
  for(const [seconds,expected] of [[900,false],[660,false],[659,true],[60,true],[59,false],[0,false]]){
    assert.equal(validEntryWindow(close,t-seconds*1000),expected);
  }
  assert.equal(validEntryWindow("2026-11-30T06:15:00Z",Date.parse("2026-11-30T06:10:00Z")),false);
});
test("Eastern daylight savings and malformed dates",()=>{
  for(const close of ["2026-11-01T05:45:00Z","2026-11-01T06:45:00Z","2026-08-22T05:45:00Z"]){
    assert.equal(validEntryWindow(close,Date.parse(close)-840000),true);
  }
  assert.equal(validEntryWindow("invalid"),false);
});
