"use strict";
// Plan a bounded advance request without moving the real quote timestamp.
function planMinuteRead(target,receivedAt){
 if(!Number.isSafeInteger(receivedAt))return {ok:false,reason:"INVALID_CLOCK"};
 if(target===undefined)return {ok:true,waitMs:0};
 if(!Number.isSafeInteger(target)||target%60000!==0||target<receivedAt-2000||target>receivedAt+8000)
  return {ok:false,reason:"TARGET_OUTSIDE_WINDOW"};
 return {ok:true,waitMs:Math.max(0,target-receivedAt)};
}
function startReason(target,started){
 if(target!==undefined&&started<target)return "STARTED_EARLY";
 if(target!==undefined&&started>target+2000)return "STARTED_LATE";
 return null;
}
function observationReason(target,started,observedAt){
 if(!Number.isSafeInteger(started)||!Number.isSafeInteger(observedAt)||observedAt<started)return "INVALID_CLOCK";
 const reason=startReason(target,started);
 if(reason)return reason;
 if(observedAt-started>2000||(target!==undefined&&observedAt>target+2000))return "LATE_RESPONSE";
 return null;
}
// Timers can wake slightly before the wall-clock boundary. Recheck actual
// time rather than discarding an otherwise valid minute or inventing a timestamp.
async function waitForMinute(target,{now=Date.now,sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms))}={}){
 let started=now();
 for(let i=0;i<8&&target!==undefined&&started<target;i++){
  const remaining=target-started;
  if(remaining>8000)break;
  await sleep(Math.max(1,remaining));
  started=now();
 }
 return started;
}
module.exports={planMinuteRead,startReason,observationReason,waitForMinute};
