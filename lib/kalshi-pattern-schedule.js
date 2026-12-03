"use strict";
// Pattern schedule v2, mirrored rules use the original's time and duration.
// Deliberately separate from the legacy order route; never authorize an order solely by time.
const VERSION="coin-pattern-hours-v2";
const COINS=Object.freeze(["BTC","ETH","SOL","XRP","DOGE","BNB","HYPE","NEAR","ZEC"]);
const all=COINS.join(" ");
const row=(id,left,duration,hour,width,original,mirror)=>({id,left,duration,hour,width,original:original.split(" "),mirror:mirror.split(" ")});
const rules=[
 row(1,9,3,0,24,all,"BTC ETH SOL HYPE"),
 row(2,3,10,0,24,"BTC ETH XRP DOGE BNB HYPE ZEC","SOL XRP HYPE"),
 row(3,4,9,0,24,"BTC SOL XRP DOGE HYPE NEAR ZEC","BTC HYPE NEAR ZEC"),
 row(4,9,4,0,24,"BTC ETH SOL XRP BNB HYPE NEAR ZEC","ETH DOGE"),
 row(5,13,1,15,1,"BTC SOL XRP DOGE BNB HYPE NEAR ZEC","BTC SOL DOGE HYPE ZEC"),
 row(6,12,2,7,1,"BTC ETH SOL DOGE BNB NEAR ZEC","SOL XRP HYPE NEAR ZEC"),
 row(7,8,6,0,24,all,"ETH SOL DOGE HYPE ZEC"),
 row(8,13,1,4,4,"BTC ETH XRP DOGE BNB HYPE NEAR","BTC HYPE ZEC"),
 row(9,11,2,12,4,"BTC ETH SOL XRP DOGE HYPE NEAR ZEC","DOGE"),
 row(10,3,4,0,24,"BTC ETH SOL XRP DOGE BNB HYPE ZEC","SOL XRP HYPE ZEC")
];
const eastern=new Intl.DateTimeFormat("en-US",{timeZone:"America/New_York",hour:"2-digit",hourCycle:"h23"});
function coinForTicker(ticker){
 const m=typeof ticker==="string"&&ticker.match(/^KX([A-Z0-9]+)15M-[A-Za-z0-9-]+$/);
 return m&&COINS.includes(m[1])?m[1]:null;
}
function eligibleRules(ticker,closeTime,now=Date.now()){
 const coin=coinForTicker(ticker),close=Date.parse(closeTime);
 if(!coin||!Number.isFinite(close)||!Number.isFinite(now)||now<close-900000||now>=close)return [];
 return rules.flatMap(r=>{
  const entry=close-r.left*60000,hour=Number(eastern.format(new Date(entry)));
  if(now<entry||now>entry+2000||hour<r.hour||hour>=r.hour+r.width)return [];
  return [false,true].filter(m=>r[m?"mirror":"original"].includes(coin)).map(m=>({id:r.id,mirrored:m,left:r.left,duration:r.duration}));
 });
}
module.exports={VERSION,COINS,coinForTicker,eligibleRules};
