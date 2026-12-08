"use strict";
// Password-based Start authorization. No phone registration or stored password.
// Clients get a short-lived, HMAC-protected session only after password check.
const crypto=require("node:crypto");
const LIFETIME_MS=8*60*60*1000;
const ORDER_LIFETIME_MS=24*60*60*1000;
const lifetime=scope=>scope==="kalshi-orders-v1"?ORDER_LIFETIME_MS:LIFETIME_MS;
function fail(error,status=403) {
  throw Object.assign(new Error(error),{status});
}
function requiredPassword() {
  const p=process.env.PASSWORD;
  if(typeof p!=="string" || p.length===0)
    fail("PASSWORD_NOT_CONFIGURED",503);
  return p;
}
function hmac(data) {
  const key=crypto.createHash("sha256")
    .update("kalshi-start-session-v1\0").update(requiredPassword(),"utf8").digest();
  return crypto.createHmac("sha256",key).update(data).digest();
}
function startSession(body,scope="kalshi-orders-v1") {
  const expected=crypto.createHash("sha256")
    .update(requiredPassword(),"utf8").digest();
  const actual=crypto.createHash("sha256")
    .update(typeof body.password==="string"?body.password:"","utf8").digest();
  if(!crypto.timingSafeEqual(expected,actual)) {
    // No entered or configured password (or hashes) are ever logged.
    console.warn("KALSHI_START_PASSWORD_MISMATCH");
    fail("PASSWORD_INCORRECT",401);
  }
  return issueSession(scope);
}
function issueSession(scope) {
  const expiresAt=Date.now()+lifetime(scope);
  const data=Buffer.from(JSON.stringify({
    scope,issuedAt:Date.now(),expiresAt,
    nonce:crypto.randomBytes(16).toString("hex")
  })).toString("base64url");
  return {sessionToken:data+"."+hmac(data).toString("base64url"),expiresAt};
}
function authenticate(req,scope="kalshi-orders-v1") {
  requiredPassword();
  const authorization=req.headers?.authorization??req.headers?.Authorization;
  if(typeof authorization!=="string" || !authorization.startsWith("Bearer "))
    fail("TRADING_PASSWORD_REQUIRED");
  const token=authorization.slice(7);
  if(token.length>2048)fail("TRADING_SESSION_INVALID");
  const parts=token.split(".");
  if(parts.length!==2 || parts.some(p=>!p || !/^[A-Za-z0-9_-]+$/.test(p)))
    fail("TRADING_SESSION_INVALID");
  const expected=hmac(parts[0]);
  const provided=Buffer.from(parts[1],"base64url");
  if(provided.length!==expected.length ||
      !crypto.timingSafeEqual(provided,expected))
    fail("TRADING_SESSION_INVALID");
  let session;
  try {session=JSON.parse(Buffer.from(parts[0],"base64url").toString());}
  catch {fail("TRADING_SESSION_INVALID");}
  const now=Date.now();
  if(session.scope!==scope ||
      !Number.isSafeInteger(session.issuedAt) ||
      session.issuedAt>now+10000 ||
      !Number.isSafeInteger(session.expiresAt) ||
      session.expiresAt>session.issuedAt+lifetime(scope) ||
      session.expiresAt<=now)
    fail("TRADING_SESSION_EXPIRED");
}
module.exports={startSession,authenticate,startHistorySession:()=>issueSession("kalshi-history-v1")};
