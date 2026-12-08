"use strict";
const VERSION="btc-both-six-minutes-daily30-v3", RULE_ID=92;
const hour=new Intl.DateTimeFormat("en-US",{timeZone:"America/New_York",hour:"2-digit",hourCycle:"h23"});
function dailyEvidence(q,id,mirrored){
 if(id!==RULE_ID||typeof mirrored!=="boolean"||!q||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker)||!Number.isSafeInteger(q.exchangeIndex)||q.exchangeIndex<0||
 !Number.isSafeInteger(q.observedAt)||!Number.isSafeInteger(q.yesBid)||!Number.isSafeInteger(q.yesAsk)||q.yesBid<0||q.yesBid>=q.yesAsk||q.yesAsk>10000)return null;
 const ask=mirrored?10000-q.yesBid:q.yesAsk;
 if(ask<5500||ask>7400)return null;
 const close=Date.parse(q.closeTime),target=close-360000;
 if(!Number.isFinite(close)||target%60000!==0||q.observedAt<target||q.observedAt>target+2000)return null;
 const h=Number(hour.format(new Date(target)));
 return h>=8&&h<20?{id,mirrored,side:mirrored?"NO":"YES",limitUnits:ask}:null;
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,RULE_ID,dailyEvidence,enabled};
