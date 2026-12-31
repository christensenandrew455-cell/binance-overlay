"use strict";
// Password-based Start authorization. No phone registration or stored password.
// Clients get a short-lived, HMAC-protected session only after password check.
const crypto=require("node:crypto");
// Every scope lasts 8 hours, matching README and the phone's expiry check
// (KalshiPhoneApi.sessionExpiryValid rejects expiries beyond ~8h10m; a 24h
// orders session made START fail with TRADING_SESSION_INVALID).
const LIFETIME_MS=8*60*60*1000;
// A password START may auto-refresh its 8h tokens while trading stays
// active, but the chain dies 7 days after the password was entered:
// then START + password are required again. A stolen token therefore
// cannot be extended forever, and STOP clears the phone's token.
const MAX_CHAIN_MS=7*24*60*60*1000;
const HISTORY_SCOPE="kalshi-history-v1";
function fail(error,status=403) {
  throw Object.assign(new Error(error),{status});
}
function requiredPassword() {
  const p=process.env.PASSWORD;
  if(typeof p!=="string" || p.length===0)
    fail("PASSWORD_NOT_CONFIGURED",503);
  return p;
}
function hmac(data,scope) {
  // The history scope is issued WITHOUT a password (public market history),
  // so its token must never be keyed by the trading password: a freely
  // obtainable token would otherwise be an offline password-guessing oracle
  // (known data + HMAC under a fast SHA-256-derived password key), and a
  // cracked password mints a full orders session. Key history tokens by the
  // high-entropy Kalshi private key instead, domain-separated by scope.
  let key;
  if(scope===HISTORY_SCOPE) {
    const material=process.env.KALSHI_API_KEY;
    if(typeof material!=="string" || material.length===0)
      fail("HISTORY_NOT_CONFIGURED",503);
    key=crypto.createHash("sha256")
      .update("kalshi-history-session-v1\0").update(material,"utf8").digest();
  } else {
    key=crypto.createHash("sha256")
      .update("kalshi-start-session-v1\0").update(requiredPassword(),"utf8").digest();
  }
  return crypto.createHmac("sha256",key).update(data).digest();
}
function startSession(body,scope="kalshi-orders-v1") {
  const expected=crypto.createHash("sha256")
    .update(requiredPassword(),"utf8").digest();
  const actual=crypto.createHash("sha256")
    .update(typeof body?.password==="string"?body.password:"","utf8").digest();
  if(!crypto.timingSafeEqual(expected,actual)) {
    // No entered or configured password (or hashes) are ever logged.
    console.warn("KALSHI_START_PASSWORD_MISMATCH");
    fail("PASSWORD_INCORRECT",401);
  }
  return issueSession(scope);
}
function issueSession(scope,authAt=Date.now()) {
  const now=Date.now();
  const expiresAt=Math.min(now+LIFETIME_MS,authAt+MAX_CHAIN_MS);
  const data=Buffer.from(JSON.stringify({
    scope,issuedAt:now,expiresAt,authAt,
    nonce:crypto.randomBytes(16).toString("hex")
  })).toString("base64url");
  return {sessionToken:data+"."+hmac(data,scope).toString("base64url"),expiresAt};
}
function authenticate(req,scope="kalshi-orders-v1") {
  const authorization=req?.headers?.authorization??req.headers?.Authorization;
  if(typeof authorization!=="string" || !authorization.startsWith("Bearer "))
    fail("TRADING_PASSWORD_REQUIRED");
  const token=authorization.slice(7);
  if(token.length>2048)fail("TRADING_SESSION_INVALID");
  const parts=token.split(".");
  if(parts.length!==2 || parts.some(p=>!p || !/^[A-Za-z0-9_-]+$/.test(p)))
    fail("TRADING_SESSION_INVALID");
  const expected=hmac(parts[0],scope);
  const provided=Buffer.from(parts[1],"base64url");
  if(provided.length!==expected.length ||
      !crypto.timingSafeEqual(provided,expected))
    fail("TRADING_SESSION_INVALID");
  let session;
  try {session=JSON.parse(Buffer.from(parts[0],"base64url").toString());}
  catch {fail("TRADING_SESSION_INVALID");}
  if(!session || typeof session!=="object")fail("TRADING_SESSION_INVALID");
  const now=Date.now();
  if(session.scope!==scope ||
      !Number.isSafeInteger(session.issuedAt) ||
      session.issuedAt>now+10000 ||
      !Number.isSafeInteger(session.expiresAt) ||
      session.expiresAt>session.issuedAt+LIFETIME_MS ||
      session.expiresAt<=now)
    fail("TRADING_SESSION_EXPIRED");
  const authAt=session.authAt??session.issuedAt; // pre-refresh tokens
  if(!Number.isSafeInteger(authAt) || authAt>session.issuedAt+10000 ||
      now>=authAt+MAX_CHAIN_MS)
    fail("TRADING_SESSION_EXPIRED");
  return {...session,authAt};
}
// Exchange a still-valid orders token for a fresh 8h one, same chain.
function refreshSession(req) {
  const session=authenticate(req);
  return issueSession(session.scope,session.authAt);
}
module.exports={startSession,authenticate,refreshSession,startHistorySession:()=>issueSession(HISTORY_SCOPE)};
