"use strict";
// Andrew's dead-zone method. Fixed lines 35/40/45, guard is not a buy/sell line.
// Units are 1/10000 dollar. BTC 15m only.
const VERSION="btc-deadzone-20-40-guard45-lower35-v1",RULE_ID=95;
const HIT_UNITS=2000,BUY_UNITS=4000,GUARD_UNITS=4500,LOWER_UNITS=3500;
const MAX_CONTRACTS=100,MIN_BUDGET_CENTS=47,PERCENTS=[1,2,5,10],DEFAULT_PERCENT=2;
function percentStake(balance,percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<0||!PERCENTS.includes(percent))throw Error("INVALID_RISK_STATE");
 return Math.min(Math.floor(balance/100)*percent+Math.floor((balance%100)*percent/100),
   (GUARD_UNITS/100+2)*MAX_CONTRACTS);
}
// Floored at one contract (47c) when balance covers it, matching the phone,
// so $10 at 2% trades 1 contract instead of never fitting an order.
function stake(balance,percent=DEFAULT_PERCENT){
 const raw=percentStake(balance,percent);
 return balance>=MIN_BUDGET_CENTS?Math.max(raw,MIN_BUDGET_CENTS):raw;
}
function valid(q){
 return q&&/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker)&&
 Number.isSafeInteger(q.exchangeIndex)&&q.exchangeIndex>=0&&Number.isSafeInteger(q.observedAt)&&
 Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&
 q.yesBid>=0&&q.yesBid<=q.yesAsk&&q.yesAsk<=10000;
}
const ask=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
// Server-verifiable evidence: first side crossed down to 20c, then that same
// side crossed up through the buy mark (40c first, 45c after a guard sell).
function evidence(hitPrior,hit,prior,entry,{id,mirrored,markUnits,cycle,percent}={}){
 if(id!==RULE_ID||typeof mirrored!=="boolean"||![BUY_UNITS,GUARD_UNITS].includes(markUnits)||
  !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||!PERCENTS.includes(percent)||
  ![hitPrior,hit,prior,entry].every(valid))return null;
 const side=mirrored?"NO":"YES";
 const same=[hit,prior,entry].every(q=>q.ticker===hitPrior.ticker&&q.closeTime===hitPrior.closeTime&&
   q.exchangeIndex===hitPrior.exchangeIndex);
 const close=Date.parse(entry.closeTime);
 if(!same||!Number.isFinite(close)||entry.observedAt>=close||entry.observedAt<close-900000)return null;
 if(!(hitPrior.observedAt<hit.observedAt&&hit.observedAt<=prior.observedAt&&prior.observedAt<entry.observedAt))return null;
 // The hit side crossed down to 20c; the other side did not cross first in
 // these two observations (it cannot also be at/below 20c ask).
 if(!(ask(hitPrior,side)>HIT_UNITS&&ask(hit,side)<=HIT_UNITS))return null;
 if(!(ask(prior,side)<markUnits&&ask(entry,side)>=markUnits&&ask(entry,side)<=markUnits+200))return null;
 return {id,mirrored,side,limitUnits:markUnits,markUnits,cycle,percent};
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,RULE_ID,HIT_UNITS,BUY_UNITS,GUARD_UNITS,LOWER_UNITS,MAX_CONTRACTS,
 MIN_BUDGET_CENTS,PERCENTS,DEFAULT_PERCENT,stake,percentStake,evidence,enabled,valid,ask};
