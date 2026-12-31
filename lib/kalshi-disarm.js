"use strict";
// STOP disarm registry (build 1048, Andrew wifi fix 2026-12-21).
// Server arms now survive a phone disconnect (wifi loss must not kill
// trading), so STOP needs an explicit signal distinct from a dropped
// connection: the phone POSTs pattern_disarm before closing its stream
// and the stream's verifySession checks this registry before every
// order and on every heartbeat. In-process only: Vercel may route the
// disarm POST to a different instance than the stream, in which case
// that stream keeps trading until its rotation/close timer (<=285s)
// or a superseding arm. No shared store exists on this hosting; that
// limit is stated, not hidden. Keyed by a hash of the session token,
// never the token itself.
const crypto=require("node:crypto");
const disarmed=new Map(); // sessionHash -> expiryMs
const TTL_MS=9*60*60*1000; // outlives the 8h session
function sessionHash(req){
  const auth=String(req?.headers?.authorization??req?.headers?.Authorization??"");
  if(!auth.startsWith("Bearer ")||auth.length<20)return null;
  // Key by session CHAIN (scope+authAt), not the token itself: the
  // server refreshes its token inside the autonomous chain, and a
  // phone STOP must still kill the refreshed chain. Unparseable
  // tokens fall back to the raw-token hash.
  try{
    const payload=JSON.parse(Buffer.from(auth.slice(7).split(".")[0],"base64url").toString());
    if(payload&&typeof payload.scope==="string"&&Number.isSafeInteger(payload.authAt??payload.issuedAt))
      return crypto.createHash("sha256")
        .update(payload.scope+"\0"+(payload.authAt??payload.issuedAt)).digest("hex");
  }catch{}
  return crypto.createHash("sha256").update(auth.slice(7)).digest("hex");
}
function disarm(req,now=Date.now()){
  const h=sessionHash(req);if(!h)return false;
  disarmed.set(h,now+TTL_MS);
  for(const [k,exp] of disarmed)if(exp<=now)disarmed.delete(k);
  return true;
}
function isDisarmed(req,now=Date.now()){
  const h=sessionHash(req);if(!h)return false;
  const exp=disarmed.get(h);
  if(exp===undefined)return false;
  if(exp<=now){disarmed.delete(h);return false;}
  return true;
}
// Supersede registry: every pattern stream open stamps the session.
// A disconnected autonomous stream whose session has since opened a
// newer stream (planned rotation / phone reconnect) must not chain
// a duplicate invocation; the newer stream owns trading. In-process
// only, same stated limit as disarm above.
const streamOpens=new Map(); // sessionHash -> latest open ms
function noteStreamOpen(req,now=Date.now()){
  const h=sessionHash(req);if(!h)return 0;
  streamOpens.set(h,now);
  for(const [k,at] of streamOpens)if(now-at>TTL_MS)streamOpens.delete(k);
  return now;
}
function superseded(req,openedAt){
  const h=sessionHash(req);if(!h)return false;
  return (streamOpens.get(h)??0)>openedAt;
}
module.exports={disarm,isDisarmed,sessionHash,noteStreamOpen,superseded,
  _clear:()=>{disarmed.clear();streamOpens.clear();}};
