"use strict";
const VERSION="btc-last-three-59-61-v2";
const RULE_ID=60;
// Evidence is signed by the bridge, based on the actual observed book.
function directEvidence(entry,id,mirrored){
 if(id!==RULE_ID||typeof mirrored!=="boolean"||!entry||
    typeof entry.ticker!=="string"||!/^KXBTC15M-[A-Za-z0-9-]+$/.test(entry.ticker))return null;
 const close=Date.parse(entry.closeTime);
 if(!Number.isFinite(close)||!Number.isSafeInteger(entry.observedAt)||
    entry.observedAt<close-180000||entry.observedAt>=close||
    !Number.isSafeInteger(entry.yesBid)||!Number.isSafeInteger(entry.yesAsk)||
    entry.yesBid<1||entry.yesAsk>9999||entry.yesBid>=entry.yesAsk||
    !Number.isSafeInteger(entry.exchangeIndex)||entry.exchangeIndex<0)return null;
 const side=mirrored?"NO":"YES";
 const ask=mirrored?10000-entry.yesBid:entry.yesAsk;
 return ask>=5900&&ask<=6100?{id,mirrored,side,limitUnits:ask}:null;
}
module.exports={VERSION,RULE_ID,directEvidence};
