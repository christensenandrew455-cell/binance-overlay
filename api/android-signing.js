// Private Android signing material is released ONLY to the exact GitHub
// Actions build on main, using a verified GitHub OIDC identity token.
// Never return this signing key from the public trading endpoint.
const crypto=require("node:crypto");
const ISSUER="https://token.actions.githubusercontent.com";
const JWKS_URL="https://token.actions.githubusercontent.com/.well-known/jwks";
const AUDIENCE="kalshi-android-release-signing";
const REPO="christensenandrew455-cell/binance-overlay";
const WORKFLOW=REPO+"/.github/workflows/build-apk.yml@refs/heads/main";
function deny(res,status,message){
  res.status(status).json({error:message});
}
function parseJsonB64(value){
  if(typeof value!=="string" || value.length>8192) throw Error("BAD_TOKEN");
  return JSON.parse(Buffer.from(value,"base64url").toString("utf8"));
}
async function verifyGithubOidc(authorization){
  if(typeof authorization!=="string" ||
      !/^Bearer [A-Za-z0-9._-]{200,10000}$/.test(authorization))
    throw Error("MISSING_ID_TOKEN");
  const encoded=authorization.slice(7).split(".");
  if(encoded.length!==3)throw Error("BAD_TOKEN");
  const [headerRaw,payloadRaw,signatureRaw]=encoded;
  const header=parseJsonB64(headerRaw);
  const claim=parseJsonB64(payloadRaw);
  const now=Math.floor(Date.now()/1000);
  if(header.alg!=="RS256" || typeof header.kid!=="string" ||
      header.kid.length>256 || header.typ!=="JWT")throw Error("BAD_HEADER");
  // Refuse tokens outside the intended repository and exact workflow.
  // Classify failures without ever logging a token or signing secret.
  if(claim.iss!==ISSUER) throw Error("CLAIM_ISSUER");
  if(claim.aud!==AUDIENCE) throw Error("CLAIM_AUDIENCE");
  if(claim.repository!==REPO) throw Error("CLAIM_REPOSITORY");
  if(String(claim.repository_id)!=="1448862212") throw Error("CLAIM_REPOSITORY_ID");
  if(claim.ref!=="refs/heads/main") throw Error("CLAIM_BRANCH");
  // GitHub organizations can customize the OIDC subject template; bind to the
  // signed repository ID, branch and exact workflow_ref instead.
  if(claim.workflow_ref!==WORKFLOW) throw Error("CLAIM_WORKFLOW");
  if(!["push","workflow_dispatch"].includes(claim.event_name)) throw Error("CLAIM_EVENT");
  if(typeof claim.exp!=="number" || claim.exp<now-10 || claim.exp>now+600 ||
      typeof claim.iat!=="number" || claim.iat>now+30 || now-claim.iat>600)
    throw Error("CLAIM_TIMESTAMP");
  const jwksRes=await fetch(JWKS_URL,{
    headers:{"Accept":"application/json"},
    signal:AbortSignal.timeout(7000)
  });
  if(!jwksRes.ok)throw Error("JWK_UNAVAILABLE");
  const jwks=await jwksRes.json();
  const jwk=Array.isArray(jwks.keys)
    ? jwks.keys.find(k=>k.kid===header.kid && k.kty==="RSA" &&
        (!k.use || k.use==="sig"))
    : null;
  if(!jwk)throw Error("JWK_NOT_FOUND");
  const publicKey=crypto.createPublicKey({key:jwk,format:"jwk"});
  const ok=crypto.verify("RSA-SHA256",Buffer.from(headerRaw+"."+payloadRaw),
    publicKey,Buffer.from(signatureRaw,"base64url"));
  if(!ok)throw Error("WRONG_SIGNATURE");
}
module.exports=async function handler(req,res){
  res.setHeader("Cache-Control","private, no-store");
  res.setHeader("X-Content-Type-Options","nosniff");
  if(req.method!=="POST")return deny(res,405,"METHOD_NOT_ALLOWED");
  try{
    await verifyGithubOidc(req.headers.authorization);
    const signingP12=process.env.KALSHI_ANDROID_SIGNING_P12_B64;
    const signingPassword=process.env.KALSHI_ANDROID_SIGNING_PASSWORD;
    if(!signingP12 || !signingPassword ||
        !/^[A-Za-z0-9+/]+={0,2}$/.test(signingP12) ||
        signingP12.length<2000 || signingPassword.length<32)
      return deny(res,503,"ANDROID_SIGNING_NOT_CONFIGURED");
    return res.status(200).json({
      pkcs12Base64:signingP12,
      password:signingPassword,
      alias:"kalshi-release",
      certificateSha256:"39d9f4783608c14fdb55e27da2b08a7c6267c5d604d42772edfe2eadc86f547d"
    });
  }catch(error){
    // Only emit this fixed internal classification. Never log OIDC JWTs,
    // signing keystore bytes, password, or request authorization headers.
    const reason=error instanceof Error ? error.message : "UNKNOWN";
    if(reason.startsWith("CLAIM_") || ["MISSING_ID_TOKEN","BAD_TOKEN",
      "BAD_HEADER","JWK_UNAVAILABLE","JWK_NOT_FOUND","WRONG_SIGNATURE"].includes(reason)) {
      console.warn("ANDROID_SIGNING_ACCESS_DENIED",reason);
    } else {
      console.warn("ANDROID_SIGNING_ACCESS_DENIED","UNKNOWN");
    }
    return deny(res,401,"GITHUB_IDENTITY_NOT_AUTHORIZED");
  }
};
