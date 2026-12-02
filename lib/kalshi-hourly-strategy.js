"use strict";
const hours=Object.freeze({
  BTC:[0,1,2,3,4,5,6,7,9,13,14,15,18,19,20,21,22,23],
  ETH:[0,1,2,3,4,5,6,7,8,9,10,11,12,13,15,17,18,19,21,23],
  SOL:Array.from({length:24},(_,i)=>i).filter(i=>i!==10),
  XRP:Array.from({length:24},(_,i)=>i).filter(i=>i!==10),
  DOGE:[0,4,5,6,7,8,9,10,11,12,13,14,16,18,19,20,21,22,23],
  BNB:[9,10,11,21],
  HYPE:Array.from({length:24},(_,i)=>i)
});
const eastern=new Intl.DateTimeFormat("en-US",{timeZone:"America/New_York",hour:"2-digit",hourCycle:"h23"});
const tickerCoin=t=>typeof t==="string"?(/^KX(BTC|ETH|SOL|XRP|DOGE|BNB|HYPE)15M-[A-Z0-9-]{1,80}$/i.exec(t)?.[1]?.toUpperCase()??null):null;
const VERSION="hourly-30-40-v1";
const COST_CEILING_CENTS=42;
function budget(equity,cash,exchangeCash){
  if([equity,cash,exchangeCash].some(v=>!Number.isSafeInteger(v)||v<0))return 0;
  return Math.min(5000,Math.floor(equity/10),cash,exchangeCash);
}
function validEntry(ticker,closeTime,signalEnd,now=Date.now()){
  const coin=tickerCoin(ticker),close=Date.parse(closeTime);
  if(!coin||!Number.isSafeInteger(close)||!Number.isSafeInteger(signalEnd)||!Number.isSafeInteger(now))return false;
  if(close%900000!==0||signalEnd%60000!==0||signalEnd<close-13*60000||signalEnd>close-60000||now<signalEnd||now-signalEnd>30000||now>=close)return false;
  return hours[coin].includes(Number(eastern.format(new Date(signalEnd))));
}
module.exports={hours,tickerCoin,VERSION,COST_CEILING_CENTS,budget,validEntry};
