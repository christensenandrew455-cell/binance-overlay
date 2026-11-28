"use strict";
// Device enrollment requires the Vercel variable named exactly "password".
// A registered Android Keystore public key is certified with an HMAC derived
// from the server-only password. The server needs no persistent device database.
const crypto = require("node:crypto");
const DAY = 24 * 60 * 60 * 1000;
function failure(code,status=403) {
  return Object.assign(new Error(code),{status});
}
function configuredPassword() {
  const value = process.env.password;
  if (typeof value !== "string" || value.length === 0)
    throw failure("DEVICE_PASSWORD_NOT_CONFIGURED",503);
  return value;
}
function mac(message) {
  const key = crypto.createHash("sha256")
    .update("kalshi-device-ticket-v1\0").update(configuredPassword()).digest();
  return crypto.createHmac("sha256",key).update(message).digest();
}
function decodePublicKey(b64) {
  if (typeof b64 !== "string" || b64.length < 64 || b64.length > 1024 ||
      !/^[a-zA-Z0-9_-]+$/.test(b64))
    throw failure("DEVICE_PUBLIC_KEY_INVALID",400);
  try {
    const key = crypto.createPublicKey({
      key:Buffer.from(b64,"base64url"),format:"der",type:"spki"
    });
    if (key.asymmetricKeyType !== "ec" ||
        key.asymmetricKeyDetails?.namedCurve !== "prime256v1")
      throw Error("not P-256");
    return key;
  } catch {
    throw failure("DEVICE_PUBLIC_KEY_INVALID",400);
  }
}
function enroll(body) {
  const expected = crypto.createHash("sha256")
    .update(configuredPassword(),"utf8").digest();
  const supplied = crypto.createHash("sha256")
    .update(typeof body.password === "string" ? body.password : "","utf8").digest();
  if (!crypto.timingSafeEqual(expected,supplied))
    throw failure("DEVICE_PASSWORD_INVALID",401);
  // Do not log, return, or persist the supplied password.
  const publicKey = body.publicKey;
  decodePublicKey(publicKey);
  const expiresAt = Date.now() + 365*DAY;
  const data = Buffer.from(JSON.stringify({v:1,publicKey,expiresAt}),"utf8")
    .toString("base64url");
  return {deviceTicket:data+"."+mac(data).toString("base64url"),expiresAt};
}
function signedContent(body) {
  // Field order is fixed on both Android and Node; never sign a JSON map's
  // implementation-dependent key order.
  return ["KALSHI_DEVICE_V1",String(body.deviceTime),body.deviceNonce,
    body.action,body.ticker??"",body.outcome??"",
    body.count===undefined?"":String(body.count),body.orderId??""].join("\n");
}
function authenticate(body) {
  configuredPassword();
  if (!["order","fills"].includes(body.action))
    throw failure("DEVICE_ACTION_NOT_ALLOWED",403);
  const ticket = body.deviceTicket;
  if (typeof ticket !== "string" || ticket.length > 4096)
    throw failure("DEVICE_AUTH_REQUIRED",403);
  const parts=ticket.split(".");
  if (parts.length!==2 || parts.some(x=>!x || !/^[A-Za-z0-9_-]+$/.test(x)))
    throw failure("DEVICE_AUTH_INVALID",403);
  const expected=mac(parts[0]);
  const actual=Buffer.from(parts[1],"base64url");
  if(actual.length!==expected.length || !crypto.timingSafeEqual(expected,actual))
    throw failure("DEVICE_AUTH_INVALID",403);
  let data;
  try {data=JSON.parse(Buffer.from(parts[0],"base64url").toString("utf8"));}
  catch {throw failure("DEVICE_AUTH_INVALID",403);}
  if(data?.v!==1 || !Number.isSafeInteger(data.expiresAt) ||
      data.expiresAt<Date.now()) throw failure("DEVICE_AUTH_EXPIRED",403);
  if(!Number.isSafeInteger(body.deviceTime) ||
      Math.abs(Date.now()-body.deviceTime)>45000 ||
      typeof body.deviceNonce!=="string" ||
      !/^[0-9a-f-]{36}$/.test(body.deviceNonce) ||
      typeof body.deviceSignature!=="string" ||
      !/^[A-Za-z0-9_-]{32,256}$/.test(body.deviceSignature))
    throw failure("DEVICE_AUTH_INVALID",403);
  const key=decodePublicKey(data.publicKey);
  const ok=crypto.verify("sha256",Buffer.from(signedContent(body),"utf8"),
    key,Buffer.from(body.deviceSignature,"base64url"));
  if(!ok) throw failure("DEVICE_AUTH_INVALID",403);
}
module.exports={enroll,authenticate,signedContent};
