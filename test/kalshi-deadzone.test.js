"use strict";
const test=require("node:test"),assert=require("node:assert/strict"),crypto=require("node:crypto");
const s=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(yesBid,yesAsk,at)=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:at,yesBid,yesAsk});

test("version/rule bumped: old 1052 strategy identity rejected",()=>{
 assert.equal(s.VERSION,"btc-slowbulk-lines-repeat-nolimit-v14");
 assert.equal(s.RULE_ID,95); // ledger id kept; VERSION is the gate
});

test("lines parity: 900 values, checksum, cross 796 purple cap90",()=>{
 assert.equal(s.BUY_LINE_UNITS.length,900);assert.equal(s.SELL_LINE_UNITS.length,900);
 const canon=s.BUY_LINE_UNITS.join(",")+";"+s.SELL_LINE_UNITS.join(",");
 const sum=crypto.createHash("sha256").update(canon).digest("hex");
 // Checksum of exact values from kalshi_slowbulk_lines.json
 // (source file sha256 a6753691d56c12a75628223f6d94217846eed8ec033f31ff33e5dee8bd921641).
 assert.equal(sum,"d9667a707c1f8b49331de4c368f92745d622434f3d5a8fea021bc6a2ab68a533");
 assert.equal(s.LINES_CHECKSUM,sum);
 assert.equal(s.CROSS_SECOND,796);
 for(let i=796;i<900;i++)assert.equal(s.BUY_LINE_UNITS[i],s.SELL_LINE_UNITS[i]);
 assert.equal(Math.max(...s.BUY_LINE_UNITS),9000);
 assert.equal(Math.max(...s.SELL_LINE_UNITS),9000);
 assert.equal(s.buyLineUnits(0),5705);assert.equal(s.sellLineUnits(0),4130);
 assert.equal(s.buyLineUnits(540),3975);assert.equal(s.sellLineUnits(540),1620);
 assert.equal(s.buyLineUnits(795),2255);assert.equal(s.sellLineUnits(795),2223);
 assert.equal(s.buyLineUnits(796),7155);assert.equal(s.sellLineUnits(796),7155);
 assert.equal(s.buyLineUnits(899),9000);
 assert.equal(s.buyLineUnits(900),null);assert.equal(s.sellLineUnits(-1),null);
 for(let i=0;i<900;i++)assert.ok(s.BUY_LINE_UNITS[i]>=s.SELL_LINE_UNITS[i]);
});

test("classify: fast/slow/exactly5s, rare boundaries, eligible 12.9/1.0",()=>{
 const at=ml=>close-ml*60000; // cross40 time for minutes-left ml
 const cls=(ml,dt)=>s.classify({closeMs:close,cross40AtMs:at(ml),lastLe30AtMs:at(ml)-dt});
 assert.equal(cls(10,5000).eligible,false);assert.equal(cls(10,5000).reason,"FAST"); // exactly 5 = fast
 assert.equal(cls(10,4999).reason,"FAST");
 assert.equal(cls(10,5001).eligible,true);
 assert.equal(cls(10,60000).eligible,true);
 // Rare: [14,15),[13,14),[0,1)
 for(const ml of [14.9,14,13.5,13,0.99,0.5,0.01])
   assert.equal(cls(ml,6000).reason,"RARE_MINUTE",String(ml));
 // Eligible boundaries: 12.9 and exactly 1.0 buy; 12.999 buys.
 for(const ml of [12.999,12.9,10,2,1.0])assert.equal(cls(ml,6000).eligible,true,String(ml));
 assert.equal(s.classify({closeMs:close,cross40AtMs:at(10),lastLe30AtMs:null}).reason,"DT30_UNKNOWN");
 assert.equal(cls(10,0).reason,"DT30_UNKNOWN");
});

test("stake: exact percent, never rounds up, cap",()=>{
 assert.equal(s.stake(8500,2),170);assert.equal(s.stake(8500,10),850);
 assert.equal(s.stake(1000,2),20);assert.equal(s.stake(47,1),0);
 assert.equal(s.MIN_BUDGET_CENTS,25);assert.equal(s.MAX_CONTRACTS,160);
 assert.equal(s.buyLimit(),9900);assert.equal(s.sizingUnits(3975),4175);
 assert.equal(s.sizingUnits(9000),9200);
});

test("evidence: hit20 + slow eligible + blue cross, no limit high fill",()=>{
 // hit sec240, cross40 sec420 (8min left, dt30 6s), entry sec540 line3975
 const hitPrior=q(2400,2500,close-660000),hit=q(1900,2000,close-659000);
 const prior=q(3700,3800,close-361000),entry=q(6800,6900,close-360000); // gap to 69: no limit
 const opts={id:95,mirrored:false,markUnits:3975,cycle:1,percent:2,
   cross40AtMs:close-480000,lastLe30AtMs:close-486000};
 const r=s.evidence(hitPrior,hit,prior,entry,opts);
 assert.equal(r.triggerUnits,3975);assert.equal(r.limitUnits,9900);assert.equal(r.eligible,true);
 // Wrong rule / old 40 mark / fast / rare all rejected.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,id:94}),{reason:"RULE"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,markUnits:4000}),{reason:"BUY_LINE"});
 assert.equal(s.evidenceWithReason(hitPrior,hit,prior,entry,
   {...opts,lastLe30AtMs:close-485000}).reason,"INELIGIBLE_FAST"); // dt30 exactly 5s
 assert.equal(s.evidenceWithReason(hitPrior,hit,prior,entry,
   {...opts,cross40AtMs:close-840000,lastLe30AtMs:close-846000}).reason,"INELIGIBLE_RARE_MINUTE");
 // Below blue line entry rejects; no hit rejects.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,q(3800,3900,close-360000),opts),{reason:"BUY_CROSS"});
 assert.deepEqual(s.evidenceWithReason(q(4900,5000,close-660000),q(4900,5000,close-659000),prior,entry,opts),{reason:"HIT_CROSS"});
});
