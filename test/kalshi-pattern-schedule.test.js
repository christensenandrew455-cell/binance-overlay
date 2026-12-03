"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {COINS,eligibleRules,coinForTicker}=require("../lib/kalshi-pattern-schedule");
const winter=Date.parse("2026-12-02T05:00:00Z"),summer=Date.parse("2026-08-02T04:00:00Z");
for(const start of [winter,summer])test("all 24 Eastern hours, rule-specific minutes and coin eligibility "+start,()=>{
 const expected={1:[9,0,24],2:[3,0,24],3:[4,0,24],4:[9,0,24],5:[13,15,1],6:[12,7,1],7:[8,0,24],8:[13,4,4],9:[11,12,4],10:[3,0,24]};
 for(let h=0;h<24;h++){
  const close=new Date(start+h*3600000+900000).toISOString();
  for(let left=1;left<=15;left++){
   const now=Date.parse(close)-left*60000;
   const btc=eligibleRules("KXBTC15M-TEST",close,now).filter(x=>!x.mirrored).map(x=>x.id);
   assert.deepEqual(btc,Object.keys(expected).map(Number).filter(id=>{const [l,first,width]=expected[id];return l===left&&h>=first&&h<first+width}));
   for(const coin of COINS){
    const matches=eligibleRules("KX"+coin+"15M-TEST",close,now);
    assert.ok(matches.every(x=>x.left===left));
    assert.deepEqual(eligibleRules("KX"+coin+"15M-TEST",close,now+2001),[]);
   }
  }
 }
});
test("exclude rule 8 original SOL and ZEC; retain separately profitable ZEC mirror",()=>{
 const close="2026-12-02T10:15:00Z",now=Date.parse(close)-13*60000;
 for(const coin of ["SOL","ZEC"])assert.ok(!eligibleRules("KX"+coin+"15M-TEST",close,now).some(x=>x.id===8&&!x.mirrored));
 assert.ok(eligibleRules("KXZEC15M-TEST",close,now).some(x=>x.id===8&&x.mirrored));
 assert.equal(coinForTicker("KXADA15M-TEST"),null);
 assert.deepEqual(eligibleRules("KXBTC15M-TEST","invalid",now),[]);
});
