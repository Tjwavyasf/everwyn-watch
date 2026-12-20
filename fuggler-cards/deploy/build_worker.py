import json
h = open(__import__('os').path.join(__import__('os').path.dirname(__file__),'..','index.html'), encoding='utf-8').read()
w = 'const HTML=' + json.dumps(h) + r''';
const J=(o,s=200)=>new Response(JSON.stringify(o),{status:s,headers:{"content-type":"application/json","cache-control":"no-store"}});
async function pid(email){const b=await crypto.subtle.digest("SHA-256",new TextEncoder().encode("fugg:"+email.trim().toLowerCase()));return [...new Uint8Array(b)].slice(0,12).map(x=>x.toString(16).padStart(2,"0")).join("")}
const int=(v,max)=>Math.max(0,Math.min(max,Math.floor(Number(v)||0)));
async function board(req,env){
  if(!env.BOARD)return J({error:"Leaderboard storage is not set up yet."},503);
  const email=req.headers.get("cf-access-authenticated-user-email");const me=email?await pid(email):null;
  if(req.method==="POST"){
    if(!me)return J({error:"Not signed in"},401);
    let b;try{b=await req.json()}catch(e){return J({error:"Bad request"},400)}
    const name=String(b.name||"").replace(/[<>\u0000-\u001f]/g,"").trim().slice(0,20);if(!name)return J({error:"Name needed"},400);
    const m={name,disc:int(b.disc,5000),total:int(b.total,1e7),mythic:int(b.mythic,5000),legend:int(b.legend,5000),t:Date.now()};
    await env.BOARD.put("p:"+me,"1",{metadata:m});
  }else if(req.method!=="GET")return J({error:"Method not allowed"},405);
  const players=[];let cursor;do{const l=await env.BOARD.list({prefix:"p:",cursor});for(const k of l.keys)if(k.metadata)players.push({id:k.name.slice(2),...k.metadata});cursor=l.list_complete?null:l.cursor}while(cursor);
  return J({me,players});
}
export default{async fetch(req,env){const u=new URL(req.url);
  if(u.pathname==="/api/board")return board(req,env);
  if(u.pathname==="/"||u.pathname==="/index.html")return new Response(HTML,{headers:{"content-type":"text/html;charset=utf-8","cache-control":"no-cache"}});
  return new Response("Not found",{status:404})}};'''
open(__import__('sys').argv[1] if len(__import__('sys').argv)>1 else '_worker.js', 'w', encoding='utf-8').write(w)
print(len(w))
