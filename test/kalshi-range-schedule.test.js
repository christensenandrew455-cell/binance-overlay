"use strict";
const assert=require("node:assert/strict");
const test=require("node:test");
const {validEntryWindow,selectedMarket}=require("../lib/kalshi-range-schedule");
test("20 eligible markets per day and only the six original minute buckets",()=>{
  for(const day of ["2026-11-30T05:00:00Z","2026-08-22T04:00:00Z"]){
    const start=Date.parse(day);
    let count=0;
    for(let i=0;i<96;i++){
      const open=start+i*900000,close=new Date(open+900000).toISOString();
      const selected=(i>=40&&i<52)||(i>=68&&i<76);
      assert.equal(selectedMarket(open),selected);
      if(selected)count++;
      for(let left=0;left<=15;left++){
        assert.equal(validEntryWindow(close,open+900000-left*60000),
          selected&&[12,10,9,8,7,5].includes(left));
      }
    }
    assert.equal(count,20);
  }
});
test("minute boundaries and malformed timestamps",()=>{
  const close="2026-11-30T15:15:00Z",t=Date.parse(close);
  for(const [seconds,expected] of [[900,false],[780,false],[779,true],[720,true],[719,false],[660,false],[659,true],[300,true],[299,false],[0,false]]) {
    assert.equal(validEntryWindow(close,t-seconds*1000),expected);
  }
  assert.equal(validEntryWindow("invalid"),false);
});
