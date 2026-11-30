"use strict";
// Same frozen 85% full-sample shortlist as KalshiRangeSchedule.kt.
// Zero = excluded; high*100+low minutes remaining.
const ranges=Object.freeze([
        1401, 1201, 501, 1102, // 00:00 ET
        0, 1401, 1401, 801, // 01:00 ET
        1101, 1310, 1201, 801, // 02:00 ET
        501, 1409, 1205, 0, // 03:00 ET
        0, 0, 501, 1401, // 04:00 ET
        1406, 0, 1007, 0, // 05:00 ET
        701, 0, 1301, 0, // 06:00 ET
        1206, 603, 1205, 501, // 07:00 ET
        1206, 1207, 1412, 1401, // 08:00 ET
        601, 0, 1413, 0, // 09:00 ET
        501, 501, 1201, 901, // 10:00 ET
        0, 0, 1401, 1401, // 11:00 ET
        0, 1308, 0, 1001, // 12:00 ET
        801, 601, 1201, 1205, // 13:00 ET
        0, 502, 0, 1004, // 14:00 ET
        1411, 0, 501, 1411, // 15:00 ET
        1001, 0, 1401, 701, // 16:00 ET
        0, 0, 401, 1404, // 17:00 ET
        1101, 501, 1412, 1407, // 18:00 ET
        1207, 301, 301, 1407, // 19:00 ET
        0, 0, 601, 1302, // 20:00 ET
        701, 1110, 801, 601, // 21:00 ET
        1408, 1401, 801, 906, // 22:00 ET
        1001, 1001, 1201, 1202 // 23:00 ET
]);
const eastern=new Intl.DateTimeFormat("en-US",{timeZone:"America/New_York",hour:"2-digit",minute:"2-digit",hourCycle:"h23"});
function slot(ms){
  const parts=Object.fromEntries(eastern.formatToParts(new Date(ms)).map(p=>[p.type,p.value]));
  return Number(parts.hour)*4+Math.floor(Number(parts.minute)/15);
}
function validEntryWindow(closeTime,now=Date.now()){
  const close=Date.parse(closeTime);
  if(!Number.isFinite(close)||now<close-900000||now>=close)return false;
  const code=ranges[slot(close-900000)];
  const left=Math.floor((close-now)/60000);
  return code!==0&&left>=code%100&&left<=Math.floor(code/100);
}
module.exports={validEntryWindow,ranges};
