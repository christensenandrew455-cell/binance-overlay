"use strict";
// Original schedule; keep in sync with KalshiRangeSchedule.kt.
const eastern=new Intl.DateTimeFormat("en-US",{timeZone:"America/New_York",hour:"2-digit",hourCycle:"h23"});
const leftMinutes=new Set([12,10,9,8,7,5]);
function selectedMarket(ms){
  const hour=Number(eastern.format(new Date(ms)));
  return (hour>=10&&hour<13)||(hour>=17&&hour<19);
}
function validEntryWindow(closeTime,now=Date.now()){
  const close=Date.parse(closeTime);
  if(!Number.isFinite(close)||!Number.isFinite(now)||now<close-900000||now>=close)return false;
  return selectedMarket(close-900000)&&selectedMarket(now)&&leftMinutes.has(Math.floor((close-now)/60000));
}
module.exports={validEntryWindow,selectedMarket};
